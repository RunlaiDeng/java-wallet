# Third-party source and candidate artifact

- `src/main/java/com/github/kiulian/converter`: unmodified Apache-2.0 BCH converter
  [source](https://github.com/sealedtx/bitcoin-cash-converter/tree/7fba2c700e16c165d4979e360d0d9fcbdd5e3c82)
  from commit `7fba2c700e16c165d4979e360d0d9fcbdd5e3c82`.
- The verification-only `LegacyOperatorPasswordVerifier.kt` adapts the
  historical empty-prefix Md5Crypt/B64 format from Apache Commons Codec 1.16.0,
  [Apache-2.0 source](https://repo.maven.apache.org/maven2/commons-codec/commons-codec/1.16.0/commons-codec-1.16.0-sources.jar).
  It adapts the upstream algorithm originally credited to Poul-Henning Kamp.
  It uses the JDK digest primitive, does not generate new legacy passwords and
  exists only to migrate already stored historical verifiers to PBKDF2.
  See `commons-codec-legacy-Apache-2.0.txt` and `commons-codec-legacy-NOTICE.txt`.
- Tokencore is GPLv3. This candidate uses the pinned Maven payload from
  [Tokencore CI run 51962627655](https://github.com/RunlaiDeng/tokencore/actions/runs/51962627655)
  (source commit `6ff0b4411c483a8e835e8ced010f9e5268f17b6c`).
  The complete [corresponding source tree](https://github.com/RunlaiDeng/tokencore/tree/6ff0b4411c483a8e835e8ced010f9e5268f17b6c) includes build scripts and is archived in the same CI artifact as `tokencore-3.0.0-rc.34-source.tar.gz` with SHA-256
  `37bde486efdd2a9edb2974fdb279bd84662b0b477fe67254320fd6359ef225b1`.
  This is not a GitHub Release. The pre-release executable is used in local/CI smoke
  environments, not distributed as a GitHub release. A separately approved distribution
  must carry the complete corresponding source/build scripts and applicable GPLv3 notices.
