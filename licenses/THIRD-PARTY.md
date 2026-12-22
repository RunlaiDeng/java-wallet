# Third-party source and candidate artifact

- `src/main/java/com/github/kiulian/converter`: unmodified Apache-2.0 BCH converter
  [source](https://github.com/sealedtx/bitcoin-cash-converter/tree/7fba2c700e16c165d4979e360d0d9fcbdd5e3c82)
  from commit `7fba2c700e16c165d4979e360d0d9fcbdd5e3c82`.
- Tokencore is GPLv3. This candidate uses the pinned Maven payload from
  [Tokencore CI run 51144185011](https://github.com/RunlaiDeng/tokencore/actions/runs/51144185011)
  (source commit `833208a7b8e123fb147cbaa038e6b8611b3ec5be`).
  The corresponding complete sources and build scripts are in that same CI
  artifact as `tokencore-3.0.0-source.tar.gz` with SHA-256
  `d9a9df4327c57e0f0b49034bb078c23b46d0fcd345d034b90fd3a180e0225807`.
  This is not a GitHub Release. The pre-release executable is used in local/CI smoke
  environments, not distributed as a GitHub release. A separately approved distribution
  must carry the complete corresponding source/build scripts and applicable GPLv3 notices.
