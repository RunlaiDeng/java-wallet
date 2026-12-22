#!/usr/bin/env bash
set -euo pipefail
root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
pin="$root/gradle/tokencore-candidate.properties"
out="$root/.wallet-candidate/tokencore-candidate-maven.zip"
expected="$(sed -n 's/^archiveSha256=//p' "$pin")"
commit="$(sed -n 's/^sourceCommit=//p' "$pin")"
version="$(sed -n 's/^version=//p' "$pin")"
[[ "$expected" =~ ^[a-f0-9]{64}$ && "$commit" =~ ^[a-f0-9]{40}$ && "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-rc\.[0-9]+)?$ ]]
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
zip="$work/build/distributions/tokencore-${version}-maven.zip"
sha_check "$zip"
mv -- "$zip" "$out"
printf 'Verified %s (unpublished build input, not a Release).\n' "$out"
