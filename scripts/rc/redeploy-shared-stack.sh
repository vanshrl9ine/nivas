#!/usr/bin/env bash
# Redeploy a nivas checkout onto the shared demo stack (release candidate).
#
#   export NIVAS_RUN_DIR=<the stack's run dir>          # <svc>.pid and <svc>.log live here
#   export NIVAS_CONTRACT_ADMIN_EMAIL=... NIVAS_CONTRACT_ADMIN_PASSWORD=...   # an ADMIN, for the backfill
#   scripts/rc/redeploy-shared-stack.sh --checkout /path/to/nivas --dry-run  # print the plan, change nothing
#   scripts/rc/redeploy-shared-stack.sh --checkout /path/to/nivas            # do it
#
# Steps, in order (see scripts/README.md, "Redeploying the shared stack"):
#   build     ./mvnw -DskipTests package in the checkout, low heap, under the heavy lock
#   stage     copy the ten jars to $NIVAS_RUN_DIR/releases/<sha>-<time>/ (the running jars are never rebuilt in place)
#   backup    pg_dumpall of the shared Postgres to $NIVAS_RUN_DIR/backups/ (mode 600 from the start), while the old
#             services still run, so a failed backup stops the run before anything is down
#   stop      stop only the processes named by $NIVAS_RUN_DIR/<svc>.pid, after checking each is that service's jar
#   start     start each service in turn with infra/env/local-stack + the launch overrides; Flyway migrates on start;
#             wait for its readiness before the next
#   backfill  listing snapshot republish -> user republish -> consumer lag 0 -> search rebuild
#             (docs/runbooks/launch-backfill.md)
#   verify    readiness of every service, the gateway's public health
#
# Only the Docker infra (Postgres, Kafka, Redis, Elasticsearch) is read; no container is started, stopped or
# changed. MinIO and Mailpit are used only when they answer on localhost; otherwise email stays on the logging
# provider and photo uploads stay off (DEC-40: the S3 fake is test code, not part of a service jar).

set -euo pipefail

SERVICES=(identity-service otp-service notification-service listing-service search-service lead-service
          engagement-service monetization-service analytics-service gateway)
declare -A PORT=([identity-service]=8081 [listing-service]=8082 [search-service]=8083 [lead-service]=8084
                 [engagement-service]=8085 [monetization-service]=8086 [analytics-service]=8087
                 [notification-service]=8088 [otp-service]=8089 [gateway]=8080)
GATEWAY_MANAGEMENT_PORT=8180
ALL_STEPS=(build stage backup stop start backfill verify)
ALLOWED_ORIGINS="http://localhost:3000,http://localhost:5173$(for p in $(seq 3100 3110); do printf ',http://localhost:%s' "$p"; done)"
SMS_STUB=http://127.0.0.1:9119
RAZORPAY_STUB=http://127.0.0.1:9109
GA_STUB=http://127.0.0.1:9129

CHECKOUT=""
RUN_DIR="${NIVAS_RUN_DIR:-}"
HEAVY_LOCK="${NIVAS_HEAVY_LOCK:-}"
DRY_RUN=0
STEPS=("${ALL_STEPS[@]}")
PAYMENTS=mock
JVM_HEAP=384m
BUILD_HEAP=1g
MIN_FREE_MB=2500
PER_SERVICE_MB=600
READY_TIMEOUT=240
LAG_TIMEOUT=600
PG_CONTAINER=nivas-postgres
KAFKA_CONTAINER=nivas-kafka
API=http://localhost:8080
EXTRA_ENV=()
ONLY_SERVICES=()

usage() {
  sed -n '2,25p' "$0" | sed 's/^# \{0,1\}//'
  cat <<'EOF'
Options:
  --checkout DIR        nivas checkout to deploy (required)
  --run-dir DIR         the stack's run dir (default $NIVAS_RUN_DIR)
  --heavy-lock FILE     flock file for the build (default $NIVAS_HEAVY_LOCK; none: build unlocked)
  --dry-run             print every command and run only read-only checks
  --only STEPS          comma list of steps to run (e.g. backfill,verify)
  --skip STEPS          comma list of steps to leave out (e.g. build to use the checkout's existing jars)
  --payments MODE       mock (default, infra/env/local-stack) or razorpay-stub (the Razorpay stub on 9109)
  --env KEY=VALUE       extra NIVAS_* setting for every service, applied last (repeatable)
  --services LIST       build, stage, stop and start only these services (comma list); backfill and verify
                        still cover every service
  --api URL             the gateway for the backfill and health (default http://localhost:8080; local only)
  --kafka-container N   Kafka container for the consumer-lag check (default nivas-kafka)
  --postgres-container N  Postgres container for the backup (default nivas-postgres)
  --jvm-heap SIZE       -Xmx per service (default 384m, as today)
  --min-free-mb N       memory the build needs free before it starts (default 2500)
  --ready-timeout S     seconds to wait for each service's readiness (default 240)
EOF
}

die() { echo "redeploy: $*" >&2; exit 1; }
say() { printf '\n== %s\n' "$*"; }
note() { printf '   %s\n' "$*"; }

while [ $# -gt 0 ]; do
  case "$1" in
    --checkout) CHECKOUT="${2:?}"; shift 2 ;;
    --run-dir) RUN_DIR="${2:?}"; shift 2 ;;
    --heavy-lock) HEAVY_LOCK="${2:?}"; shift 2 ;;
    --dry-run) DRY_RUN=1; shift ;;
    --only) IFS=, read -r -a STEPS <<<"${2:?}"; shift 2 ;;
    --skip)
      IFS=, read -r -a _skip <<<"${2:?}"; _keep=()
      for s in "${STEPS[@]}"; do [[ " ${_skip[*]} " == *" $s "* ]] || _keep+=("$s"); done
      STEPS=("${_keep[@]}"); shift 2 ;;
    --payments) PAYMENTS="${2:?}"; shift 2 ;;
    --env) EXTRA_ENV+=("${2:?}"); shift 2 ;;
    --services) IFS=, read -r -a ONLY_SERVICES <<<"${2:?}"; shift 2 ;;
    --api) API="${2:?}"; shift 2 ;;
    --kafka-container) KAFKA_CONTAINER="${2:?}"; shift 2 ;;
    --postgres-container) PG_CONTAINER="${2:?}"; shift 2 ;;
    --jvm-heap) JVM_HEAP="${2:?}"; shift 2 ;;
    --min-free-mb) MIN_FREE_MB="${2:?}"; shift 2 ;;
    --ready-timeout) READY_TIMEOUT="${2:?}"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) die "unknown option $1 (see --help)" ;;
  esac
done

for s in "${STEPS[@]}"; do [[ " ${ALL_STEPS[*]} " == *" $s "* ]] || die "unknown step '$s' (steps: ${ALL_STEPS[*]})"; done
EVERY_SERVICE=("${SERVICES[@]}")
if [ "${#ONLY_SERVICES[@]}" -gt 0 ]; then
  for s in "${ONLY_SERVICES[@]}"; do [ -n "${PORT[$s]+x}" ] || die "unknown service '$s' (services: ${SERVICES[*]})"; done
  _picked=(); for s in "${SERVICES[@]}"; do [[ " ${ONLY_SERVICES[*]} " == *" $s "* ]] && _picked+=("$s"); done
  SERVICES=("${_picked[@]}")
fi
want() { [[ " ${STEPS[*]} " == *" $1 "* ]]; }
[ -n "$CHECKOUT" ] || die "--checkout is required"
CHECKOUT="$(cd "$CHECKOUT" && pwd -P)" || die "no such checkout"
[ -x "$CHECKOUT/mvnw" ] && [ -d "$CHECKOUT/services/gateway" ] || die "$CHECKOUT is not a nivas checkout"
[ -f "$CHECKOUT/infra/env/local-stack" ] || die "$CHECKOUT has no infra/env/local-stack (BE1-13)"
[ -n "$RUN_DIR" ] || die "set NIVAS_RUN_DIR or --run-dir (the directory holding <svc>.pid and <svc>.log)"
[ -d "$RUN_DIR" ] || die "run dir $RUN_DIR does not exist"
RUN_DIR="$(cd "$RUN_DIR" && pwd -P)"
case "$PAYMENTS" in mock|razorpay-stub) ;; *) die "--payments is mock or razorpay-stub" ;; esac
case "$API" in http://localhost:*|http://127.0.0.1:*) ;; *) die "the API must be local" ;; esac

STAMP="$(date +%Y%m%d-%H%M%S)"
SHA="$(git -C "$CHECKOUT" rev-parse --short HEAD 2>/dev/null || echo unknown)"
DIRTY=""; [ -z "$(git -C "$CHECKOUT" status --porcelain --untracked-files=no 2>/dev/null)" ] || DIRTY="-dirty"
RELEASE_DIR="$RUN_DIR/releases/$SHA$DIRTY-$STAMP"
TMP="$(mktemp -d)"; chmod 700 "$TMP"; trap 'rm -rf "$TMP"' EXIT

secretish() { [[ "$1" =~ (KEY|SECRET|TOKEN|PASSWORD|PEPPER|ADMIN_EMAILS) ]]; }

# Print a command; run it unless this is a dry run.
run() {
  printf '   $'; printf ' %q' "$@"; printf '\n'
  [ "$DRY_RUN" = 1 ] || "$@"
}

port_owner() { fuser -n tcp "$1" 2>/dev/null | tr -s ' ' '\n' | grep -E '^[0-9]+$' | head -1 || true; }
port_open() { (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null; }
mem_available_mb() { awk '/^MemAvailable:/ {print int($2/1024)}' /proc/meminfo; }
rss_mb() { awk '/^VmRSS:/ {print int($2/1024)}' "/proc/$1/status" 2>/dev/null || echo 0; }

# The jar a java process runs, or nothing when it is not "java ... -jar <jar>".
jar_of() {
  local pid="$1" prev="" arg
  [ -r "/proc/$pid/cmdline" ] || return 0
  while IFS= read -r -d '' arg; do
    if [ "$prev" = "-jar" ]; then printf '%s' "$arg"; return 0; fi
    prev="$arg"
  done <"/proc/$pid/cmdline"
}

# Is pid the given service's java process (services/<svc>/target/<svc>-x.jar or releases/.../<svc>.jar)?
is_service_process() {
  local pid="$1" svc="$2" jar
  jar="$(jar_of "$pid")"
  [ -n "$jar" ] && [[ "$(basename "$jar")" =~ ^${svc}(-[0-9][^/]*)?\.jar$ ]]
}

# ---------------------------------------------------------------- environment
# Placeholder DLT ids for every SMS template the checkout registers (a template without one is refused).
sms_template_ids() {
  local file="$CHECKOUT/services/notification-service/src/main/java/com/nivas/notification/sms/SmsTemplates.java"
  local names n=1 out="" t
  names="$(grep -oE '"[a-z_]+\.[a-z_]+", new SmsTemplate' "$file" 2>/dev/null | cut -d'"' -f2 || true)"
  [ -n "$names" ] || names="otp.sign_in otp.verify_phone otp.lead_contact lead.new lead.contact_revealed"
  for t in $names; do out="$out${out:+,}$t=$((1107000000000000 + n))"; n=$((n + 1)); done
  printf '%s' "$out"
}

declare -A ENV_VAL=()
ENV_KEYS=()
setenv() { [ -n "${ENV_VAL[$1]+x}" ] || ENV_KEYS+=("$1"); ENV_VAL[$1]="$2"; }

build_env() {
  local k v
  # The same list scripts/env.sh "stack" exports, with localhost for the compose container names.
  while IFS='=' read -r k v; do setenv "$k" "$v"; done < <(grep -E '^NIVAS_[A-Z0-9_]+=' "$CHECKOUT/infra/env/local-stack")
  setenv NIVAS_ENV local
  setenv NIVAS_SMTP_HOST localhost
  setenv NIVAS_MEDIA_S3_ENDPOINT http://localhost:9000
  if [ -n "${NIVAS_EDGE_TRUSTED_KEY:-}" ]; then setenv NIVAS_EDGE_TRUSTED_KEY "$NIVAS_EDGE_TRUSTED_KEY"; fi
  [ "${#ENV_VAL[NIVAS_EDGE_TRUSTED_KEY]}" -ge 32 ] || die "the edge key must be at least 32 characters"
  setenv NIVAS_LOG_OTP_CODES true
  setenv NIVAS_ALLOWED_ORIGINS "$ALLOWED_ORIGINS"
  if [ -n "${NIVAS_CONTRACT_ADMIN_EMAIL:-}" ] && [[ ",${ENV_VAL[NIVAS_ADMIN_EMAILS]:-}," != *",$NIVAS_CONTRACT_ADMIN_EMAIL,"* ]]; then
    setenv NIVAS_ADMIN_EMAILS "${ENV_VAL[NIVAS_ADMIN_EMAILS]:+${ENV_VAL[NIVAS_ADMIN_EMAILS]},}$NIVAS_CONTRACT_ADMIN_EMAIL"
  fi

  # Mailpit and MinIO only when they answer; otherwise the in-process fallbacks.
  if port_open 1025 && curl -fs -m 3 -o /dev/null http://localhost:8025/api/v1/info; then
    MAILPIT=yes
    # A Mailpit started without MP_SMTP_AUTH_ACCEPT_ANY (DEC-110 b) offers no AUTH, and notification's default
    # mail.smtp.auth=true then fails every send as "SMTP authentication failed". No username, no AUTH.
    [ -n "${ENV_VAL[NIVAS_SMTP_USERNAME]:-}" ] || setenv NIVAS_SMTP_AUTH false
    # Production needs NIVAS_PUBLIC_API_URL with SMTP (OPS-2): without it alerts carry only a mailto
    # List-Unsubscribe (no RFC 8058 one-click URL, no List-Unsubscribe-Post) and SMS asks for no status callback.
    [ -n "${ENV_VAL[NIVAS_PUBLIC_API_URL]:-}" ] || setenv NIVAS_PUBLIC_API_URL "$API"
  else
    MAILPIT=no; setenv NIVAS_EMAIL_PROVIDER logging
  fi
  if curl -fs -m 3 -o /dev/null http://localhost:9000/minio/health/live; then
    MINIO=yes
  else
    MINIO=no; setenv NIVAS_MEDIA_UPLOADS_ENABLED false
  fi

  # Vendor stubs (scripts/stubs): SMS through the Exotel-shaped stub, GA Measurement Protocol to the GA stub.
  # Stub credentials are placeholders the stub accepts; they are not secrets.
  setenv NIVAS_SMS_PROVIDER exotel
  setenv NIVAS_SMS_BASE_URL "$SMS_STUB"
  setenv NIVAS_SMS_ACCOUNT_SID stub-account
  setenv NIVAS_SMS_API_KEY stub-api-key
  setenv NIVAS_SMS_API_TOKEN stub-api-token
  setenv NIVAS_SMS_SENDER_ID NIVASS
  setenv NIVAS_SMS_DLT_ENTITY_ID 1101000000000099
  setenv NIVAS_SMS_DLT_TEMPLATE_IDS "$(sms_template_ids)"
  setenv NIVAS_GA_MP_ENABLED true
  setenv NIVAS_GA_MP_BASE_URL "$GA_STUB"
  setenv NIVAS_GA_MEASUREMENT_ID G-STUB000000
  setenv NIVAS_GA_API_SECRET stub-ga-api-secret
  if [ "$PAYMENTS" = razorpay-stub ]; then
    setenv NIVAS_PAYMENT_GATEWAY razorpay
    setenv NIVAS_RAZORPAY_BASE_URL "$RAZORPAY_STUB"
  fi

  for kv in "${EXTRA_ENV[@]}"; do
    [[ "$kv" =~ ^NIVAS_[A-Z0-9_]+= ]] || die "--env takes NIVAS_KEY=VALUE, got '${kv%%=*}'"
    [[ "$kv" =~ ^NIVAS_(PORT|DB_URL|CLIENT_SECRET)= ]] && die "${kv%%=*} is per service; it cannot be set for all"
    setenv "${kv%%=*}" "${kv#*=}"
  done
}

print_env() {
  local k
  for k in "${ENV_KEYS[@]}"; do
    if secretish "$k"; then note "$k=<redacted>"; else note "$k=${ENV_VAL[$k]}"; fi
  done
}

# ---------------------------------------------------------------- preflight
declare -A OLD=()   # service -> the live pid to stop

preflight() {
  say "Preflight (read-only)"
  note "checkout $CHECKOUT at $SHA$DIRTY; run dir $RUN_DIR; steps: ${STEPS[*]}$([ "$DRY_RUN" = 1 ] && echo '; DRY RUN')"
  [ -z "$DIRTY" ] || note "WARNING: the checkout has uncommitted changes; the build includes them"
  command -v java >/dev/null || die "java is not on PATH (JDK 21)"
  command -v fuser >/dev/null || die "fuser is needed to check port owners"
  command -v python3 >/dev/null || die "python3 is needed (stubs, JSON)"

  local name port
  for name in postgres:5432 redis:6379 elasticsearch:9200 kafka:29092; do
    port_open "${name#*:}" || die "${name%%:*} is not answering on localhost:${name#*:}"
  done
  note "infra answers: Postgres 5432, Redis 6379, Elasticsearch 9200, Kafka 29092"
  if want backup || want backfill; then
    docker inspect "$PG_CONTAINER" "$KAFKA_CONTAINER" >/dev/null 2>&1 || die "containers $PG_CONTAINER/$KAFKA_CONTAINER not found"
  fi

  build_env
  note "Mailpit: $MAILPIT$([ "$MAILPIT" = no ] && echo ' -> NIVAS_EMAIL_PROVIDER=logging')$([ "${ENV_VAL[NIVAS_SMTP_AUTH]:-}" = false ] && echo ' (SMTP without AUTH)')"
  note "MinIO: $MINIO$([ "$MINIO" = no ] && echo ' -> NIVAS_MEDIA_UPLOADS_ENABLED=false')"
  note "payments: $PAYMENTS"

  # Each service: the pid file's process must be that service, and own its port.
  local svc pid owner stop_mb=0
  want stop || want start || SERVICES_CHECKED=no
  for svc in "${SERVICES[@]}"; do
    [ "${SERVICES_CHECKED:-yes}" = yes ] || break
    port="${PORT[$svc]}"; pid=""
    [ -f "$RUN_DIR/$svc.pid" ] && pid="$(tr -dc 0-9 <"$RUN_DIR/$svc.pid")"
    owner="$(port_owner "$port")"
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
      is_service_process "$pid" "$svc" || die "$svc.pid names pid $pid, which is not $svc's jar ($(jar_of "$pid")); stop it by hand"
      [ -z "$owner" ] || [ "$owner" = "$pid" ] || die "port $port is held by pid $owner, not $svc's pid $pid"
      OLD[$svc]="$pid"; stop_mb=$((stop_mb + $(rss_mb "$pid")))
      note "$svc: pid $pid on :$port ($(jar_of "$pid"))"
    else
      [ -z "$owner" ] || die "$svc's pid file is stale but port $port is held by pid $owner; not ours to stop"
      note "$svc: not running (pid file ${pid:-missing}); port $port free"
    fi
  done

  if want start; then
    local avail need
    avail="$(mem_available_mb)"; need=$(( ${#SERVICES[@]} * PER_SERVICE_MB ))
    note "memory: ${avail} MB available now, ${stop_mb} MB held by the processes to stop, about ${need} MB needed"
    if [ $((avail + stop_mb)) -lt "$need" ]; then
      die "not enough memory for ${#SERVICES[@]} services; free some first (nothing was changed)"
    fi
  fi
  if want build; then
    local avail; avail="$(mem_available_mb)"
    [ "$avail" -ge "$MIN_FREE_MB" ] || die "the build needs ${MIN_FREE_MB} MB free, ${avail} MB available (nothing was changed)"
    # Building where the stack runs from would rewrite jars under live JVMs.
    local jar
    for svc in "${!OLD[@]}"; do
      jar="$(jar_of "${OLD[$svc]}")"
      [[ "$jar" == /* ]] || jar="$(readlink -f "/proc/${OLD[$svc]}/cwd")/$jar"
      [[ "$jar" != "$CHECKOUT"/services/* ]] \
        || die "$svc runs from $CHECKOUT's target/; deploy another checkout, or --skip build"
    done
  fi
  if want backfill && { [ -z "${NIVAS_CONTRACT_ADMIN_EMAIL:-}" ] || [ -z "${NIVAS_CONTRACT_ADMIN_PASSWORD:-}" ]; }; then
    local msg="the backfill signs in as an ADMIN: set NIVAS_CONTRACT_ADMIN_EMAIL and NIVAS_CONTRACT_ADMIN_PASSWORD, or --skip backfill"
    if [ "$DRY_RUN" = 1 ]; then note "WARNING: $msg"; else die "$msg"; fi
  fi
  if want start; then
    say "Service environment (every service; NIVAS_PORT, NIVAS_DB_URL and client secrets stay at each service's default)"
    print_env
  fi
}

# ---------------------------------------------------------------- steps
step_build() {
  say "Build ($CHECKOUT)"
  local lock=()
  if [ -n "$HEAVY_LOCK" ]; then lock=(flock "$HEAVY_LOCK"); else note "no heavy lock given; building unlocked"; fi
  local modules=()
  if [ "${#ONLY_SERVICES[@]}" -gt 0 ]; then
    modules=(-am -pl "$(printf 'services/%s,' "${SERVICES[@]}" | sed 's/,$//')")
  fi
  (cd "$CHECKOUT" && run env MAVEN_OPTS="-Xmx$BUILD_HEAP -XX:+UseSerialGC" "${lock[@]}" ./mvnw -q -B -T 1 -DskipTests "${modules[@]}" package) \
    || die "the build failed; nothing was stopped"
  local svc
  for svc in "${SERVICES[@]}"; do
    [ "$DRY_RUN" = 1 ] || [ -f "$CHECKOUT/services/$svc/target/$svc-0.1.0-SNAPSHOT.jar" ] || die "the build did not produce $svc's jar"
  done
}

step_stage() {
  say "Stage jars in $RELEASE_DIR"
  run mkdir -p "$RELEASE_DIR"
  local svc jar
  for svc in "${SERVICES[@]}"; do
    jar="$CHECKOUT/services/$svc/target/$svc-0.1.0-SNAPSHOT.jar"
    [ "$DRY_RUN" = 1 ] || [ -f "$jar" ] || die "missing $jar (build first)"
    run cp "$jar" "$RELEASE_DIR/$svc.jar"
  done
  [ "$DRY_RUN" = 1 ] || printf '%s %s%s %s\n' "$CHECKOUT" "$SHA" "$DIRTY" "$STAMP" >"$RELEASE_DIR/SOURCE"
}

step_stop() {
  say "Stop the stack's service processes (by the run dir's pids only)"
  local svc pid i
  for svc in "${SERVICES[@]}"; do
    pid="${OLD[$svc]:-}"; [ -n "$pid" ] || continue
    is_service_process "$pid" "$svc" || die "pid $pid is no longer $svc; stopping here"
    run kill -TERM "$pid"
  done
  [ "$DRY_RUN" = 1 ] && return 0
  for svc in "${SERVICES[@]}"; do
    pid="${OLD[$svc]:-}"; [ -n "$pid" ] || continue
    for i in $(seq 1 60); do kill -0 "$pid" 2>/dev/null || break; sleep 0.5; done
    if kill -0 "$pid" 2>/dev/null && is_service_process "$pid" "$svc"; then
      note "$svc (pid $pid) did not stop in 30 s; KILL"; kill -KILL "$pid"; sleep 1
    fi
    note "$svc stopped"
  done
  mkdir -p "$RUN_DIR/prev-$STAMP"
  for svc in "${SERVICES[@]}"; do
    [ ! -f "$RUN_DIR/$svc.log" ] || mv "$RUN_DIR/$svc.log" "$RUN_DIR/prev-$STAMP/"
    [ ! -f "$RUN_DIR/$svc.pid" ] || mv "$RUN_DIR/$svc.pid" "$RUN_DIR/prev-$STAMP/"
  done
  note "previous logs and pid files moved to $RUN_DIR/prev-$STAMP"
}

step_backup() {
  say "Back up Postgres before any migration"
  local out="$RUN_DIR/backups/pg-$STAMP.sql.gz"
  run mkdir -p "$RUN_DIR/backups"
  printf '   $ docker exec %s pg_dumpall -U nivas --clean --if-exists | gzip > %s\n' "$PG_CONTAINER" "$out"
  if [ "$DRY_RUN" = 0 ]; then
    # Owner-only from the first byte (RC-OPS-TESTS-4): the dump holds every service's data. It runs before the stop
    # step, so a failed dump ends the run with the old services still up, and leaves no partial file behind.
    if ! (umask 077 && set -o pipefail &&
          docker exec "$PG_CONTAINER" pg_dumpall -U nivas --clean --if-exists | gzip >"$out.part"); then
      rm -f "$out.part"
      die "the Postgres backup failed; nothing was stopped"
    fi
    mv "$out.part" "$out"
    note "$(du -h "$out" | cut -f1) written (mode $(stat -c %a "$out"))"
  fi
}

ensure_stubs() {
  local up=0 p
  for p in 9109 9119 9129; do curl -fs -m 2 -o /dev/null "http://127.0.0.1:$p/__health" && up=$((up + 1)); done
  if [ "$up" = 3 ]; then note "vendor stubs already answer on 9109/9119/9129; reusing them"; return 0; fi
  [ "$up" = 0 ] || die "only $up of the 3 vendor stubs answer; stop or fix them first"
  for p in 9109 9119 9129; do [ -z "$(port_owner "$p")" ] || die "port $p is taken by pid $(port_owner "$p"), not a stub"; done
  printf '   $ cd %q && NIVAS_RUN_DIR=%q setsid nohup python3 scripts/stubs/all_stubs.py > %q 2>&1 &\n' \
    "$CHECKOUT" "$RUN_DIR" "$RUN_DIR/stubs.log"
  [ "$DRY_RUN" = 1 ] && return 0
  (cd "$CHECKOUT" || exit 1
   NIVAS_RUN_DIR="$RUN_DIR" setsid nohup python3 scripts/stubs/all_stubs.py >"$RUN_DIR/stubs.log" 2>&1 </dev/null &
   echo $! >"$RUN_DIR/stubs.pid")
  for _ in $(seq 1 20); do
    up=0; for p in 9109 9119 9129; do curl -fs -m 2 -o /dev/null "http://127.0.0.1:$p/__health" && up=$((up + 1)); done
    [ "$up" = 3 ] && { note "vendor stubs up (pid $(cat "$RUN_DIR/stubs.pid"))"; return 0; }
    sleep 0.5
  done
  die "the vendor stubs did not start; see $RUN_DIR/stubs.log"
}

readiness_url() {
  if [ "$1" = gateway ]; then echo "http://127.0.0.1:$GATEWAY_MANAGEMENT_PORT/actuator/health/readiness"
  else echo "http://127.0.0.1:${PORT[$1]}/actuator/health/readiness"; fi
}

# Top-level "status" of an actuator health answer (components may come first).
status_up() { python3 -c 'import json, sys
try:
    sys.exit(json.load(sys.stdin).get("status") != "UP")
except ValueError:
    sys.exit(1)' <<<"$1"; }
is_ready() { status_up "$(curl -fsS -m 3 "$(readiness_url "$1")" 2>/dev/null)"; }

FAILED=()
start_one() {
  local svc="$1" jar="$RELEASE_DIR/$1.jar" log="$RUN_DIR/$1.log" pid k i
  printf '   $ cd %q && env <service environment> setsid nohup java -Xmx%s -jar %q > %q 2>&1 &\n' \
    "$CHECKOUT" "$JVM_HEAP" "$jar" "$log"
  [ "$DRY_RUN" = 1 ] && return 0
  [ -z "$(port_owner "${PORT[$svc]}")" ] || { note "$svc: port ${PORT[$svc]} is taken; not started"; FAILED+=("$svc"); return 0; }
  (
    cd "$CHECKOUT"
    # Nothing from the caller's NIVAS_* (admin password, NIVAS_PORT ...) reaches a service.
    for k in $(compgen -v NIVAS_ || true); do unset "$k"; done
    for k in "${ENV_KEYS[@]}"; do export "$k=${ENV_VAL[$k]}"; done
    setsid nohup java "-Xmx$JVM_HEAP" -jar "$jar" >"$log" 2>&1 </dev/null &
    echo $! >"$RUN_DIR/$svc.pid"
  )
  pid="$(cat "$RUN_DIR/$svc.pid")"
  for i in $(seq 1 "$READY_TIMEOUT"); do
    if ! kill -0 "$pid" 2>/dev/null; then
      note "$svc (pid $pid) exited during start; last log lines:"; tail -n 25 "$log" | sed 's/^/      /'
      FAILED+=("$svc"); return 0
    fi
    is_ready "$svc" && break
    sleep 1
  done
  if ! is_ready "$svc"; then
    note "$svc (pid $pid) not ready after ${READY_TIMEOUT}s; see $log"; FAILED+=("$svc"); return 0
  fi
  local fly
  fly="$(grep -hoE 'Successfully applied [0-9]+ migrations? to schema "[a-z_]+", now at version v[0-9_.]+|Schema "[a-z_]+" is up to date\. No migration necessary|Current version of schema "[a-z_]+": [0-9_.]+' "$log" | tail -2 | paste -sd ';' || true)"
  if grep -qE 'FlywayException|Migration .* failed|FlywayValidateException' "$log"; then
    note "$svc: ready, but its log reports a Flyway error; check $log"; FAILED+=("$svc"); return 0
  fi
  note "$svc ready (pid $pid, ${i}s)${fly:+; Flyway: $fly}"
}

step_start() {
  say "Start services from $RELEASE_DIR (Flyway migrates each on start)"
  local svc
  for svc in "${SERVICES[@]}"; do
    [ "$DRY_RUN" = 1 ] || [ -f "$RELEASE_DIR/$svc.jar" ] || die "$svc is not staged in $RELEASE_DIR"
  done
  ensure_stubs
  for svc in "${SERVICES[@]}"; do start_one "$svc"; done
  if [ "${#FAILED[@]}" -gt 0 ]; then
    note "FAILED: ${FAILED[*]}"
  fi
}

# ---------------------------------------------------------------- backfill
AUTH="$TMP/auth-header"
admin_login() {
  # shellcheck disable=SC2016  # the variable name is printed on purpose, not its value
  printf '   $ curl -X POST %s/api/v1/auth/login  (as $NIVAS_CONTRACT_ADMIN_EMAIL)\n' "$API"
  [ "$DRY_RUN" = 1 ] && return 0
  local body
  body="$(python3 -c 'import json, os; print(json.dumps({"email": os.environ["NIVAS_CONTRACT_ADMIN_EMAIL"], "password": os.environ["NIVAS_CONTRACT_ADMIN_PASSWORD"]}))' \
    | curl -sS -m 30 -H 'Content-Type: application/json' --data-binary @- "$API/api/v1/auth/login")" \
    || die "admin sign-in failed (network)"
  (umask 077; printf '%s' "$body" | python3 -c '
import json, sys
try:
    d = json.load(sys.stdin)
except ValueError:
    sys.exit("admin sign-in: not JSON")
t = d.get("accessToken")
if not t:
    sys.exit("admin sign-in refused: %s" % (d.get("code") or d.get("title") or "no token"))
if (d.get("user") or {}).get("role") != "ADMIN":
    print("   note: the signed-in user does not show the ADMIN role; the admin calls may answer 403", file=sys.stderr)
print("Authorization: Bearer " + t)' >"$AUTH") || die "admin sign-in failed"
}

# admin_call METHOD PATH TIMEOUT -> body on stdout; dies on non-2xx
admin_call() {
  printf '   $ curl -X %s %s%s  (admin bearer)\n' "$1" "$API" "$2" >&2
  [ "$DRY_RUN" = 1 ] && { echo '{}'; return 0; }
  local out code
  out="$(curl -sS -m "$3" -X "$1" -H @"$AUTH" -w '\n%{http_code}' "$API$2")" || die "$1 $2 failed (timeout or network)"
  code="${out##*$'\n'}"; out="${out%$'\n'*}"
  [[ "$code" =~ ^2 ]] || die "$1 $2 answered $code: ${out:0:300}"
  printf '%s' "$out"
}

consumer_lag() {
  docker exec -e KAFKA_HEAP_OPTS="-Xmx128m -Xms32m" "$KAFKA_CONTAINER" \
    /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:29092 --describe --all-groups 2>/dev/null |
  awk -v topics="nivas.listing.v1,nivas.user.v1" '
    BEGIN { n = split(topics, t, ","); for (i = 1; i <= n; i++) want[t[i]] = 1 }
    $1 != "GROUP" && NF >= 7 && ($2 in want) {
      # A group with no live member (an old or renamed consumer) never drains: listed, not waited for.
      if ($7 == "-") { idle[$1] = 1; next }
      seen[$2]++
      if ($4 == "-") lag = ($5 == "-" ? 0 : $5); else lag = ($6 == "-" ? 0 : $6)
      total += lag; per[$2] += lag
    }
    END {
      missing = ""; for (k in want) if (!(k in seen)) missing = missing " " k
      line = ""; for (k in want) line = line sprintf(" %s=%d", k, per[k])
      quiet = ""; for (g in idle) quiet = quiet " " g
      printf "%d|%s|%s|%s\n", total, missing, line, quiet
    }'
}

step_backfill() {
  say "Launch backfill (docs/runbooks/launch-backfill.md)"
  if [ "${#FAILED[@]}" -gt 0 ]; then note "skipped: services failed to start (${FAILED[*]})"; return 0; fi
  admin_login
  local r
  r="$(admin_call POST /api/v1/admin/listings/snapshots/republish 900)"; note "listing snapshots: $r"
  r="$(admin_call POST /api/v1/admin/users/republish 900)"; note "users: $r"

  printf '   $ docker exec %s kafka-consumer-groups.sh --bootstrap-server localhost:29092 --describe --all-groups  (until lag 0 on nivas.listing.v1, nivas.user.v1)\n' "$KAFKA_CONTAINER"
  if [ "$DRY_RUN" = 0 ]; then
    local waited=0 lag total missing
    while :; do
      lag="$(consumer_lag)"; total="${lag%%|*}"; missing="$(cut -d'|' -f2 <<<"$lag")"
      if [ "$total" = 0 ] && [ -z "${missing// /}" ]; then
        note "consumer lag 0 (groups with a live member):$(cut -d'|' -f3 <<<"$lag")"
        [ -z "$(cut -d'|' -f4 <<<"$lag" | tr -d ' ')" ] || note "not waited for, no live member:$(cut -d'|' -f4 <<<"$lag")"
        break
      fi
      [ "$waited" -lt "$LAG_TIMEOUT" ] || die "consumer lag still ${total}${missing:+ (no live group yet on$missing)} after ${LAG_TIMEOUT}s"
      sleep 5; waited=$((waited + 5))
    done
  fi

  r="$(admin_call POST /api/v1/admin/index/rebuild 1200)"; note "search rebuild: $r"
  r="$(admin_call GET /api/v1/admin/index 30)"; note "search index: $r"
  if [ "$DRY_RUN" = 0 ] && ! python3 -c 'import json, sys; sys.exit(json.load(sys.stdin).get("rebuildRecommended") is not False)' <<<"$r"; then
    die "search still recommends a rebuild"
  fi
}

step_verify() {
  say "Readiness of every service"
  local svc bad=0
  for svc in "${EVERY_SERVICE[@]}"; do
    printf '   $ curl %s\n' "$(readiness_url "$svc")"
    [ "$DRY_RUN" = 1 ] && continue
    if is_ready "$svc"; then note "$svc UP"; else note "$svc NOT READY"; bad=1; fi
  done
  printf '   $ curl %s/actuator/health\n' "$API"
  if [ "$DRY_RUN" = 0 ]; then
    if status_up "$(curl -fsS -m 5 "$API/actuator/health" 2>/dev/null)"; then note "gateway public health UP"; else note "gateway public health NOT UP"; bad=1; fi
    [ "$bad" = 0 ] || die "not every service is ready"
  fi
}

prune_releases() {
  # Keep the release just started and the one before; drop older ones nothing runs from.
  [ "$DRY_RUN" = 0 ] && [ -d "$RUN_DIR/releases" ] || return 0
  local keep=2 d
  # shellcheck disable=SC2012  # release names are <sha>-<time>, written by this script
  while IFS= read -r d; do
    if grep -qs -- "$d/" /proc/[0-9]*/cmdline 2>/dev/null; then continue; fi
    rm -rf -- "$d"; note "pruned old release $d"
  done < <(ls -1dt "$RUN_DIR"/releases/*/ 2>/dev/null | sed 's:/$::' | tail -n +$((keep + 1)))
}

# ---------------------------------------------------------------- main
preflight
want build && step_build
if want start && ! want stage; then
  # The newest staged release that holds every selected service's jar: a --services release (one service)
  # must not hide the full release the others run from.
  RELEASE_DIR=""
  # shellcheck disable=SC2012  # release names are <sha>-<time>, written by this script
  while IFS= read -r _rel; do
    _all=1
    for _svc in "${SERVICES[@]}"; do [ -f "$_rel/$_svc.jar" ] || { _all=0; break; }; done
    if [ "$_all" = 1 ]; then RELEASE_DIR="$_rel"; break; fi
  done < <(ls -1dt "$RUN_DIR"/releases/*/ 2>/dev/null | sed 's:/$::')
  [ -n "$RELEASE_DIR" ] || die "no staged release in $RUN_DIR/releases holds ${SERVICES[*]}; include the stage step"
fi
want stage && step_stage
want backup && step_backup
want stop && step_stop
want start && step_start
want backfill && step_backfill
want verify && step_verify
want start && prune_releases
[ "${#FAILED[@]}" = 0 ] || die "services failed: ${FAILED[*]}"
say "Done$([ "$DRY_RUN" = 1 ] && echo ' (dry run: nothing was changed)')"
