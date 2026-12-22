#!/usr/bin/env bash
set -euo pipefail
shopt -s nullglob
jars=(build/libs/java-wallet-*.jar)
if (( ${#jars[@]} != 1 )); then
  echo "Build exactly one wallet jar first: ./gradlew --no-daemon clean check bootJar" >&2
  exit 1
fi
exec java -jar "${jars[0]}" "$@"
