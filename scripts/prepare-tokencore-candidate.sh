#!/usr/bin/env bash
set -euo pipefail
root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
out="$root/.wallet-candidate/tokencore-3.0.0-maven.zip"
expected=98a989e51fb3fda0121188a6c76dc1299de6a0735a0cb427db329e0224d2a87f
commit=833208a7b8e123fb147cbaa038e6b8611b3ec5be
sha_check() {
  if command -v sha256sum >/dev/null; then
    printf '%s  %s\n' "$expected" "$1" | sha256sum --check
  else
    printf '%s  %s\n' "$expected" "$1" | shasum --algorithm 256 --check
  fi
}
if test -f "$out" && sha_check "$out"; then exit 0; fi
mkdir -p "$(dirname -- "$out")"
work="$(mktemp -d "$root/.wallet-candidate/build.XXXXXXXX")"
trap 'rm -rf -- "$work"' EXIT
git -C "$work" init --quiet
git -C "$work" fetch --quiet --depth 1 https://github.com/RunlaiDeng/tokencore.git "$commit"
test "$(git -C "$work" rev-parse FETCH_HEAD)" = "$commit"
git -C "$work" checkout --quiet --detach FETCH_HEAD
(cd "$work" && ./gradlew --no-daemon clean build releaseBundle)
zip="$work/build/distributions/tokencore-3.0.0-maven.zip"
sha_check "$zip"
mv -- "$zip" "$out"
printf 'Verified %s (unpublished build input, not a Release).\n' "$out"
