#!/usr/bin/env bash
set -euo pipefail
./gradlew --no-daemon clean check bootJar
mkdir -p build/dist
cp build/libs/java-wallet-*.jar build/dist/
