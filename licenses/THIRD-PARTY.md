# Third-party source and candidate artifact

- `src/main/java/com/github/kiulian/converter`: unmodified Apache-2.0 BCH converter
  [source](https://github.com/sealedtx/bitcoin-cash-converter/tree/7fba2c700e16c165d4979e360d0d9fcbdd5e3c82)
  from commit `7fba2c700e16c165d4979e360d0d9fcbdd5e3c82`.
- Tokencore is GPLv3. This candidate uses the pinned Maven payload from
  [Tokencore CI run 51148742193](https://github.com/RunlaiDeng/tokencore/actions/runs/51148742193)
  (source commit `4463e83885e8a435bb912c9cf2f6fbc40e06b4cd`).
  The corresponding complete sources and build scripts are in that same CI
  artifact as `tokencore-3.0.0-rc.12-source.tar.gz` with SHA-256
  `2f64796c2ecb9846671d79783b956be0d1211286f6ae5b40ac7edd383bc81b49`.
  This is not a GitHub Release. The pre-release executable is used in local/CI smoke
  environments, not distributed as a GitHub release. A separately approved distribution
  must carry the complete corresponding source/build scripts and applicable GPLv3 notices.
