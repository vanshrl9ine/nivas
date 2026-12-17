#!/usr/bin/env bash
# Redeploy a nivas-web checkout as the shared demo website on :3000 (release candidate).
#
#   export NIVAS_RUN_DIR=<the stack's run dir>          # web.pid and web.log live here
#   scripts/rc/redeploy-shared-web.sh --checkout /path/to/nivas-web --nivas /path/to/nivas --dry-run
#   scripts/rc/redeploy-shared-web.sh --checkout /path/to/nivas-web --nivas /path/to/nivas
#
# Steps, in order (see scripts/README.md, "Redeploying the shared stack"):
#   stage   git archive of the checkout's HEAD into $NIVAS_RUN_DIR/web-releases/<sha>-<time>/, node_modules
#           hard-linked from the checkout (nobody's worktree is built in or served from)
#   build   next build there, with the same environment as start (DEC-46 b, DEC-52-fe1 a), low heap, heavy lock
#   stop    stop the website named by $NIVAS_RUN_DIR/web.pid (or, when that is stale, the pid given with
#           --stop-pid after checking it is a Next server on the port)
#   start   next start -p 3000 from the release
#   verify  / answers 200, robots.txt disallows everything and pages carry X-Robots-Tag noindex (NIVAS_ENV=local);
#           then the DEC-111 warm-up: POST /api/internal/revalidate and wait until / is no longer the DEC-46 (i)
#           build shell (fails after 60 s; skipped with a note for a release that has no such route yet)
#
# Environment for build and start: NEXT_PUBLIC_SITE_URL=http://localhost:3000, the gateway for the browser and for
# server rendering, NIVAS_INTERNAL_API_KEY = the backend's edge key (from <nivas>/infra/env/local-stack or
# $NIVAS_EDGE_TRUSTED_KEY), NIVAS_ENV=local, NIVAS_IMAGE_HOSTS, paid plans off unless --paid-plans on, and
# for start only, NIVAS_REVALIDATE_KEY: random per start, kept mode 600 in $NIVAS_RUN_DIR/web-revalidate.key, never
# printed.

set -euo pipefail

ALL_STEPS=(stage build stop start verify)
CHECKOUT=""
NIVAS=""
RUN_DIR="${NIVAS_RUN_DIR:-}"
HEAVY_LOCK="${NIVAS_HEAVY_LOCK:-}"
DRY_RUN=0
STEPS=("${ALL_STEPS[@]}")
PORT=3000
SITE_URL=http://localhost:3000
API=http://localhost:8080
PAID_PLANS=off
STOP_PID=""
BUILD_HEAP_MB=2048
START_HEAP_MB=768
MIN_FREE_MB=2500
READY_TIMEOUT=90
WARM_TIMEOUT=60
EXTRA_ENV=()

usage() {
  sed -n '2,20p' "$0" | sed 's/^# \{0,1\}//'
  cat <<'EOF'
Options:
  --checkout DIR      nivas-web checkout to deploy (its committed HEAD; required)
  --nivas DIR         nivas checkout whose infra/env/local-stack holds the edge key (or set NIVAS_EDGE_TRUSTED_KEY)
  --run-dir DIR       the stack's run dir (default $NIVAS_RUN_DIR)
  --heavy-lock FILE   flock file for the build (default $NIVAS_HEAVY_LOCK; none: build unlocked)
  --dry-run           print every command and run only read-only checks
  --only STEPS        comma list of steps to run;  --skip STEPS  steps to leave out
  --stop-pid PID      the running website's pid when web.pid is stale (the script prints the candidate)
  --paid-plans on|off NEXT_PUBLIC_PAID_PLANS (default off, DEC-04)
  --api URL           the gateway (default http://localhost:8080; local only)
  --port N            serve on another port, with NEXT_PUBLIC_SITE_URL=http://localhost:N (rehearsals only)
  --env KEY=VALUE     extra NEXT_PUBLIC_* or NIVAS_* for build and start, applied last (repeatable)
EOF
}

die() { echo "redeploy-web: $*" >&2; exit 1; }
say() { printf '\n== %s\n' "$*"; }
note() { printf '   %s\n' "$*"; }
run() { printf '   $'; printf ' %q' "$@"; printf '\n'; [ "$DRY_RUN" = 1 ] || "$@"; }

while [ $# -gt 0 ]; do
  case "$1" in
    --checkout) CHECKOUT="${2:?}"; shift 2 ;;
    --nivas) NIVAS="${2:?}"; shift 2 ;;
    --run-dir) RUN_DIR="${2:?}"; shift 2 ;;
    --heavy-lock) HEAVY_LOCK="${2:?}"; shift 2 ;;
    --dry-run) DRY_RUN=1; shift ;;
    --only) IFS=, read -r -a STEPS <<<"${2:?}"; shift 2 ;;
    --skip)
      IFS=, read -r -a _skip <<<"${2:?}"; _keep=()
      for s in "${STEPS[@]}"; do [[ " ${_skip[*]} " == *" $s "* ]] || _keep+=("$s"); done
      STEPS=("${_keep[@]}"); shift 2 ;;
    --stop-pid) STOP_PID="${2:?}"; shift 2 ;;
    --paid-plans) PAID_PLANS="${2:?}"; shift 2 ;;
    --api) API="${2:?}"; shift 2 ;;
    --port) PORT="${2:?}"; SITE_URL="http://localhost:$PORT"; shift 2 ;;
    --env) EXTRA_ENV+=("${2:?}"); shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) die "unknown option $1 (see --help)" ;;
  esac
done

for s in "${STEPS[@]}"; do [[ " ${ALL_STEPS[*]} " == *" $s "* ]] || die "unknown step '$s' (steps: ${ALL_STEPS[*]})"; done
want() { [[ " ${STEPS[*]} " == *" $1 "* ]]; }
[ -n "$CHECKOUT" ] || die "--checkout is required"
CHECKOUT="$(cd "$CHECKOUT" && pwd -P)" || die "no such checkout"
grep -q '"name": "nivas-web"' "$CHECKOUT/package.json" 2>/dev/null || die "$CHECKOUT is not a nivas-web checkout"
[ -n "$RUN_DIR" ] && [ -d "$RUN_DIR" ] || die "set NIVAS_RUN_DIR or --run-dir to the stack's run dir"
RUN_DIR="$(cd "$RUN_DIR" && pwd -P)"
case "$PAID_PLANS" in on|off) ;; *) die "--paid-plans is on or off" ;; esac
case "$API" in http://localhost:*|http://127.0.0.1:*) ;; *) die "the API must be local" ;; esac
[[ -z "$STOP_PID" || "$STOP_PID" =~ ^[0-9]+$ ]] || die "--stop-pid takes a pid"
[[ "$PORT" =~ ^[0-9]+$ ]] || die "--port takes a number"

STAMP="$(date +%Y%m%d-%H%M%S)"
SHA="$(git -C "$CHECKOUT" rev-parse --short HEAD)"
RELEASE_DIR="$RUN_DIR/web-releases/$SHA-$STAMP"

port_owner() { fuser -n tcp "$1" 2>/dev/null | tr -s ' ' '\n' | grep -E '^[0-9]+$' | head -1 || true; }
mem_available_mb() { awk '/^MemAvailable:/ {print int($2/1024)}' /proc/meminfo; }
cmdline() { tr '\0' ' ' <"/proc/$1/cmdline" 2>/dev/null | sed 's/ *$//' || true; }
is_next() { [[ "$(cmdline "$1")" =~ (^|[/ ])next(-server|\ start)|next-server ]]; }
pgid_of() { ps -o pgid= -p "$1" 2>/dev/null | tr -d ' '; }

# ---------------------------------------------------------------- environment
declare -A ENV_VAL=()
ENV_KEYS=()
setenv() { [ -n "${ENV_VAL[$1]+x}" ] || ENV_KEYS+=("$1"); ENV_VAL[$1]="$2"; }

build_env() {
  local key="${NIVAS_EDGE_TRUSTED_KEY:-}" hosts="images.unsplash.com"
  if [ -z "$key" ]; then
    [ -n "$NIVAS" ] || die "give --nivas <nivas checkout> (for the edge key) or set NIVAS_EDGE_TRUSTED_KEY"
    key="$(grep -E '^NIVAS_EDGE_TRUSTED_KEY=' "$NIVAS/infra/env/local-stack" | head -1 | cut -d= -f2-)"
  fi
  [ "${#key}" -ge 32 ] || die "the edge key must be at least 32 characters"
  curl -fs -m 3 -o /dev/null http://localhost:9000/minio/health/live && hosts="$hosts,http://localhost:9000"
  setenv NEXT_PUBLIC_SITE_URL "$SITE_URL"
  setenv NEXT_PUBLIC_API_BASE_URL "$API"
  setenv NIVAS_INTERNAL_API_BASE_URL "$API"
  setenv NIVAS_INTERNAL_API_KEY "$key"
  setenv NIVAS_ENV local
  setenv NIVAS_IMAGE_HOSTS "$hosts"
  setenv NEXT_PUBLIC_PAID_PLANS "$([ "$PAID_PLANS" = on ] && echo true || echo '')"
  setenv NEXT_TELEMETRY_DISABLED 1
  for kv in "${EXTRA_ENV[@]}"; do
    [[ "$kv" =~ ^(NEXT_PUBLIC|NIVAS)_[A-Z0-9_]+= ]] || die "--env takes NEXT_PUBLIC_*/NIVAS_* KEY=VALUE, got '${kv%%=*}'"
    setenv "${kv%%=*}" "${kv#*=}"
  done
}

# DEC-111: the web's warm-up key, for `next start` only (fe1: not needed at build, never NEXT_PUBLIC_*). A new random
# 64-hex key each time the site starts; the running site keeps the key it started with, so a verify-only run reuses
# the file. Mode 600; never printed and never on a command line (curl reads the header from a 600 file).
KEY_FILE="$RUN_DIR/web-revalidate.key"
HEADER_FILE="$RUN_DIR/web-revalidate.header"
new_revalidate_key() {
  ( umask 077
    head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n' >"$KEY_FILE.new" && mv -f "$KEY_FILE.new" "$KEY_FILE"
    printf 'X-Nivas-Revalidate-Key: %s\n' "$(cat "$KEY_FILE")" >"$HEADER_FILE.new" && mv -f "$HEADER_FILE.new" "$HEADER_FILE" )
  [ "$(wc -c <"$KEY_FILE")" -ge 32 ] || die "could not make the warm-up key"
}

# NODE_OPTIONS with our heap cap in place of any other (the host is near its memory limit).
node_options() {
  local kept
  kept="$(sed -E 's/--max-old-space-size=[0-9]+//g; s/  +/ /g; s/^ //; s/ $//' <<<"${NODE_OPTIONS:-}")"
  printf '%s' "${kept:+$kept }--max-old-space-size=$1"
}

# Run a command in the release dir with the web environment and nothing else from the caller's NIVAS_*/NEXT_*.
# With WITH_LOG set, the command's output goes there.
with_env() {
  local heap="$1"; shift
  local k
  printf '   $ cd %q && env <web environment> NODE_OPTIONS=%q' "$RELEASE_DIR" "$(node_options "$heap")"
  printf ' %q' "$@"; printf '\n'
  [ "$DRY_RUN" = 1 ] && return 0
  (
    cd "$RELEASE_DIR"
    for k in $(compgen -v NIVAS_; compgen -v NEXT_ || true); do unset "$k"; done
    for k in "${ENV_KEYS[@]}"; do export "$k=${ENV_VAL[$k]}"; done
    NODE_OPTIONS="$(node_options "$heap")"; export NODE_OPTIONS
    if [ -n "${WITH_LOG:-}" ]; then "$@" >"$WITH_LOG" 2>&1; else "$@"; fi
  )
}

# ---------------------------------------------------------------- preflight
OLD=""
preflight() {
  say "Preflight (read-only)"
  note "checkout $CHECKOUT at $SHA; run dir $RUN_DIR; steps: ${STEPS[*]}$([ "$DRY_RUN" = 1 ] && echo '; DRY RUN')"
  [ -z "$(git -C "$CHECKOUT" status --porcelain --untracked-files=no)" ] \
    || note "WARNING: uncommitted changes in the checkout are NOT deployed (the release is its HEAD)"
  [ -d "$CHECKOUT/node_modules/next" ] || die "$CHECKOUT has no node_modules; run npm ci there first"
  git -C "$CHECKOUT" diff --quiet HEAD -- package-lock.json \
    || die "package-lock.json differs from HEAD; node_modules may not match the release"
  command -v fuser >/dev/null || die "fuser is needed to check the port owner"
  build_env

  if want stop || want start; then
    local pid="" owner
    [ -f "$RUN_DIR/web.pid" ] && pid="$(tr -dc 0-9 <"$RUN_DIR/web.pid")"
    owner="$(port_owner "$PORT")"
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null && is_next "$pid"; then
      OLD="$pid"; note "website: pid $pid ($(cmdline "$pid" | cut -c1-80)) from $(readlink -f "/proc/$pid/cwd")"
    elif [ -n "$owner" ]; then
      if [ -z "$STOP_PID" ]; then
        die "web.pid is stale (${pid:-missing}); :$PORT is served by pid $owner ($(cmdline "$owner" | cut -c1-60), process group $(pgid_of "$owner"), in $(readlink -f "/proc/$owner/cwd")). If that is the shared website, rerun with --stop-pid $owner"
      fi
      [ "$STOP_PID" = "$owner" ] || [ "$STOP_PID" = "$(pgid_of "$owner")" ] \
        || die "--stop-pid $STOP_PID is neither the :$PORT listener ($owner) nor its process group"
      is_next "$owner" || die "pid $owner on :$PORT is not a Next server; not ours to stop"
      OLD="$owner"; note "website: pid $owner on :$PORT (given with --stop-pid), process group $(pgid_of "$owner")"
    else
      note "website: not running; :$PORT is free"
    fi
  fi
  if want build; then
    local avail; avail="$(mem_available_mb)"
    [ "$avail" -ge "$MIN_FREE_MB" ] || die "the build needs ${MIN_FREE_MB} MB free, ${avail} MB available (nothing was changed)"
    note "memory: ${avail} MB available"
  fi
  say "Web environment (build and start)"
  local k
  for k in "${ENV_KEYS[@]}"; do
    if [[ "$k" =~ (KEY|SECRET|TOKEN) ]]; then note "$k=<redacted>"; else note "$k=${ENV_VAL[$k]}"; fi
  done
  note "NIVAS_REVALIDATE_KEY=<redacted> (start only; new for each start, in $KEY_FILE, DEC-111)"
}

# ---------------------------------------------------------------- steps
step_stage() {
  say "Stage $SHA in $RELEASE_DIR"
  run mkdir -p "$RELEASE_DIR"
  printf '   $ git -C %q archive HEAD | tar -x -C %q\n' "$CHECKOUT" "$RELEASE_DIR"
  [ "$DRY_RUN" = 1 ] || git -C "$CHECKOUT" archive HEAD | tar -x -C "$RELEASE_DIR"
  # Hard links cost no space; a copy when the run dir is on another file system.
  printf '   $ cp -al %q %q   (cp -a across file systems)\n' "$CHECKOUT/node_modules" "$RELEASE_DIR/node_modules"
  if [ "$DRY_RUN" = 0 ]; then
    cp -al "$CHECKOUT/node_modules" "$RELEASE_DIR/node_modules" 2>/dev/null \
      || { rm -rf "$RELEASE_DIR/node_modules"; cp -a "$CHECKOUT/node_modules" "$RELEASE_DIR/node_modules"; }
    printf '%s %s %s\n' "$CHECKOUT" "$SHA" "$STAMP" >"$RELEASE_DIR/SOURCE"
  fi
}

step_build() {
  say "Build"
  [ "$DRY_RUN" = 1 ] || [ -f "$RELEASE_DIR/package.json" ] || die "nothing staged in $RELEASE_DIR"
  local lock=()
  if [ -n "$HEAVY_LOCK" ]; then lock=(flock "$HEAVY_LOCK"); else note "no heavy lock given; building unlocked"; fi
  if [ "$DRY_RUN" = 0 ]; then
    WITH_LOG="$RELEASE_DIR/build.log" with_env "$BUILD_HEAP_MB" "${lock[@]}" node_modules/.bin/next build \
      || { tail -n 30 "$RELEASE_DIR/build.log"; die "next build failed; see $RELEASE_DIR/build.log"; }
    note "built (log $RELEASE_DIR/build.log)"
  else
    with_env "$BUILD_HEAP_MB" "${lock[@]}" node_modules/.bin/next build
  fi
}

step_stop() {
  say "Stop the running website"
  [ -n "$OLD" ] || { note "nothing to stop"; return 0; }
  local pg target i
  pg="$(pgid_of "$OLD")"
  # The whole group when its leader is the npm/next wrapper that started the server; else the server alone.
  if [ -n "$pg" ] && [ "$pg" != "$$" ] && [ "$pg" != "$(pgid_of $$)" ] && kill -0 "$pg" 2>/dev/null \
     && [[ "$(cmdline "$pg")" =~ next ]]; then
    target="-$pg"
  else
    target="$OLD"
  fi
  run kill -TERM -- "$target"
  [ "$DRY_RUN" = 1 ] && return 0
  for i in $(seq 1 40); do [ -z "$(port_owner "$PORT")" ] && break; sleep 0.5; done
  [ -z "$(port_owner "$PORT")" ] || die ":$PORT is still served after 20 s (pid $(port_owner "$PORT")); not forcing"
  [ ! -f "$RUN_DIR/web.log" ] || mv "$RUN_DIR/web.log" "$RUN_DIR/web.log.prev-$STAMP"
  note "stopped (${i}x0.5 s)"
}

step_start() {
  say "Start next on :$PORT from $RELEASE_DIR"
  [ "$DRY_RUN" = 1 ] || [ -d "$RELEASE_DIR/.next" ] || die "$RELEASE_DIR has no build"
  [ "$DRY_RUN" = 1 ] || [ -z "$(port_owner "$PORT")" ] || die ":$PORT is taken by pid $(port_owner "$PORT")"
  printf '   (log %s, pid file %s)\n' "$RUN_DIR/web.log" "$RUN_DIR/web.pid"
  if [ "$DRY_RUN" = 1 ]; then
    with_env "$START_HEAP_MB" setsid nohup node_modules/.bin/next start -p "$PORT"
    return 0
  fi
  new_revalidate_key
  setenv NIVAS_REVALIDATE_KEY "$(cat "$KEY_FILE")"   # after the build, so only next start gets it
  with_env "$START_HEAP_MB" sh -c 'setsid nohup node_modules/.bin/next start -p "$1" >"$2" 2>&1 </dev/null & echo $! >"$3"' \
    sh "$PORT" "$RUN_DIR/web.log" "$RUN_DIR/web.pid"
  note "pid $(cat "$RUN_DIR/web.pid")"
}

step_verify() {
  say "Verify http://localhost:$PORT"
  printf '   $ curl -sI http://localhost:%s/  and  /robots.txt\n' "$PORT"
  [ "$DRY_RUN" = 1 ] && return 0
  local i code headers robots
  for i in $(seq 1 "$READY_TIMEOUT"); do
    code="$(curl -s -m 10 -o /dev/null -w '%{http_code}' "http://localhost:$PORT/" || true)"
    [ "$code" = 200 ] && break
    sleep 1
  done
  [ "$code" = 200 ] || die "/ answered ${code:-nothing} after ${READY_TIMEOUT}s; see $RUN_DIR/web.log"
  headers="$(curl -sI -m 10 "http://localhost:$PORT/")"
  robots="$(curl -s -m 10 "http://localhost:$PORT/robots.txt")"
  grep -qi '^x-robots-tag:.*noindex' <<<"$headers" || die "/ has no X-Robots-Tag noindex (NIVAS_ENV=local)"
  grep -qE '^Disallow: /\s*$' <<<"$robots" || die "robots.txt does not disallow everything (NIVAS_ENV=local)"
  note "/ 200 in ${i}s; X-Robots-Tag noindex; robots.txt Disallow: /"
  warm_up
}

# DEC-111: revalidate / and the city homes right after start, then wait until / is no longer the DEC-46 (i) build
# shell (filled in = it links at least one city, as qa2's e2e setup reads it).
warm_up() {
  local pid served route code body i cities
  pid="$(tr -dc 0-9 <"$RUN_DIR/web.pid" 2>/dev/null || true)"
  served="$(readlink "/proc/${pid:-0}/cwd" 2>/dev/null || true)"
  [ -d "$served" ] || served="$RELEASE_DIR"
  route="$(find "$served/src/app/api/internal/revalidate" -maxdepth 1 -name 'route.*' 2>/dev/null | head -1 || true)"
  if [ -z "$route" ]; then
    note "warm-up skipped: release $(basename "$served") has no /api/internal/revalidate yet (fe1, DEC-111);"
    note "/ fills on its own first revalidation (about 5 minutes after start)"
    return 0
  fi
  [ -s "$HEADER_FILE" ] || die "no warm-up key in $KEY_FILE; redeploy with the start step"
  code="$(curl -s -m 30 -o /dev/null -w '%{http_code}' -X POST -H @"$HEADER_FILE" \
          "http://localhost:$PORT/api/internal/revalidate" || true)"
  [[ "$code" =~ ^2 ]] || die "warm-up: POST /api/internal/revalidate answered ${code:-nothing} (404: the server has no key, a short one or another one)"
  cities="$(curl -s -m 10 "$API/api/v1/places/cities" | python3 -c \
    'import json,sys; print(sum(1 for c in json.load(sys.stdin) if c.get("active", True) is not False))' 2>/dev/null || echo 0)"
  if [ "${cities:-0}" = 0 ]; then
    note "warm-up: revalidate $code; no active city, so / has nothing to fill in"
    return 0
  fi
  for i in $(seq 1 "$WARM_TIMEOUT"); do
    body="$(curl -s -m 10 "http://localhost:$PORT/" || true)"
    grep -qE 'href="/city/[a-z0-9-]+"' <<<"$body" && break
    body=""; sleep 1
  done
  [ -n "$body" ] || die "warm-up: / is still the build shell ${WARM_TIMEOUT} s after revalidate (DEC-111); the deploy failed"
  note "warm-up: revalidate $code; / filled in within ${i}s"
}

prune_releases() {
  [ "$DRY_RUN" = 0 ] && [ -d "$RUN_DIR/web-releases" ] || return 0
  local d p in_use
  # shellcheck disable=SC2012  # release names are <sha>-<time>, written by this script
  while IFS= read -r d; do
    in_use=no
    for p in /proc/[0-9]*; do [[ "$(readlink "$p/cwd" 2>/dev/null)" == "$d"* ]] && { in_use=yes; break; }; done
    [ "$in_use" = yes ] && continue
    rm -rf -- "$d"; note "pruned old release $d"
  done < <(ls -1dt "$RUN_DIR"/web-releases/*/ 2>/dev/null | sed 's:/$::' | tail -n +3)
}

# ---------------------------------------------------------------- main
preflight
if ! want stage && { want build || want start; }; then
  # shellcheck disable=SC2012  # release names are <sha>-<time>, written by this script
  RELEASE_DIR="$(ls -1dt "$RUN_DIR"/web-releases/*/ 2>/dev/null | head -1 | sed 's:/$::')"
  [ -n "$RELEASE_DIR" ] || die "no staged release in $RUN_DIR/web-releases; include the stage step"
fi
want stage && step_stage
want build && step_build
want stop && step_stop
want start && step_start
want verify && step_verify
want start && prune_releases
say "Done$([ "$DRY_RUN" = 1 ] && echo ' (dry run: nothing was changed)')"
