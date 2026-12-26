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
  [Tokencore CI run 51991366798](https://github.com/RunlaiDeng/tokencore/actions/runs/51991366798)
  (source commit `e41efe9d3675cfe33ab8db953ee6091671f20452`).
  The complete [corresponding source tree](https://github.com/RunlaiDeng/tokencore/tree/e41efe9d3675cfe33ab8db953ee6091671f20452) includes build scripts and is archived in the same CI artifact as `tokencore-3.0.0-rc.37-source.tar.gz` with SHA-256
  `b21690c935b7e294c2e93693d90fe5e0f82a7c4d05260562edab21a94f1bd6a5`.
  This is not a GitHub Release. The pre-release executable is used in local/CI smoke
  environments, not distributed as a GitHub release. A separately approved distribution
  must carry the complete corresponding source/build scripts and applicable GPLv3 notices.
