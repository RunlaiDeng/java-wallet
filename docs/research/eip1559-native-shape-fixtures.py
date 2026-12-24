#!/usr/bin/env python3
"""Generate two fixed public synthetic RLP byte vectors and their offline digest.
No private keys, ECDSA signing, account lookup, RPC or broadcast.
Requires an OpenSSL CLI that provides KECCAK-256 (not standardized SHA3-256).
"""
import subprocess


def uint(n):
    return n.to_bytes((n.bit_length() + 7) // 8, "big")


def rlp(x):
    if isinstance(x, int):
        x = uint(x)
    if isinstance(x, list):
        payload = b"".join(map(rlp, x))
        prefix = (bytes([0xc0 + len(payload)]) if len(payload) < 56
                  else bytes([0xf7 + len(uint(len(payload)))]) + uint(len(payload)))
        return prefix + payload
    if len(x) == 1 and x[0] < 128:
        return x
    prefix = (bytes([0x80 + len(x)]) if len(x) < 56
              else bytes([0xb7 + len(uint(len(x)))]) + uint(len(x)))
    return prefix + x


destination = bytes.fromhex("11" * 20)
fixtures = (
    ([11155111, (1 << 63) + 7, 2_000_000_000, 40_000_000_000, 21_000,
      destination, (1 << 80) + 3, b"", [], 1,
      int("22" * 32, 16), int("33" * 32, 16)],
     "58fca20f2187da3405f2a1248901e64bb6aa565f125b5eab2b576836928502db"),
    ([11155111, 0, 0, 1, 21_000, destination, 1, b"", [], 0, 1, 2],
     "5267a51d6bb2e7e5f8f1624f0ab7fcbfe4fd2c67bf41c1633a58dd8052fa238e"),
)
for fields, expected in fixtures:
    raw = b"\x02" + rlp(fields)
    hashed = subprocess.check_output(["openssl", "dgst", "-keccak-256"],
                                     input=raw).decode().split()[-1]
    assert hashed == expected
    maximum_fee = fields[3] * fields[4]
    print(len(raw), raw.hex(), hashed, maximum_fee, maximum_fee + fields[6])
