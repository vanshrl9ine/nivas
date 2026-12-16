#!/usr/bin/env bash
# Source this before building:        source scripts/env.sh
# ...and to run services on the host
# against the local vendor stand-ins:  source scripts/env.sh stack
#
# Homebrew installs openjdk@21 keg-only, so it is not on PATH by default and
# `java -version` will still report the system JDK until you do this.
#
# "stack" also exports the local values from infra/env/local-stack (Mailpit for
# email, MinIO for photos, paid plans on with the mock gateway, every placement
# surface on sale, the local admin), with localhost in place of the compose
# container names. Do not use "stack" in the shell you run ./mvnw verify from:
# the tests expect every adapter at its default (off).

# Services start with their built-in development secrets only when NIVAS_ENV
# is local, ci or test (B1-W1-10); an unset NIVAS_ENV counts as a real stack.
export NIVAS_ENV="${NIVAS_ENV:-local}"

_candidates=(
  "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home"
  "/usr/local/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home"
)

for _c in "${_candidates[@]}"; do
  if [ -x "$_c/bin/java" ]; then
    export JAVA_HOME="$_c"
    export PATH="$JAVA_HOME/bin:$PATH"
    break
  fi
done

if [ -z "${JAVA_HOME:-}" ]; then
  if command -v /usr/libexec/java_home >/dev/null 2>&1; then
    JAVA_HOME="$(/usr/libexec/java_home -v 21 2>/dev/null)" && export JAVA_HOME \
      && export PATH="$JAVA_HOME/bin:$PATH"
  fi
fi

if [ -z "${JAVA_HOME:-}" ]; then
  echo "JDK 21 not found. Install it with: brew install openjdk@21" >&2
else
  echo "JAVA_HOME=$JAVA_HOME"
  java -version
fi

unset _candidates _c

if [ "${1:-}" = "stack" ]; then
  _nivas_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
  _nivas_file="$_nivas_root/infra/env/local-stack"
  while IFS='=' read -r _k _v; do
    case "$_k" in
      NIVAS_*) export "$_k=$_v" ;;
    esac
  done < <(grep -E '^NIVAS_[A-Z0-9_]+=' "$_nivas_file")
  # Host-run services reach the containers through their published ports.
  export NIVAS_SMTP_HOST=localhost
  export NIVAS_MEDIA_S3_ENDPOINT=http://localhost:9000
  echo "Local stack environment exported from infra/env/local-stack"
  unset _nivas_root _nivas_file _k _v
fi
