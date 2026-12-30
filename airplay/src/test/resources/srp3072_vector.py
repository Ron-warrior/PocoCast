#!/usr/bin/env python3
"""Independent SRP-6a known-answer vector used by airplay/src/test/.../Srp6aTest.kt.

Run from anywhere with Python 3 (only hashlib and built-in pow). It prints the
hex values hardcoded in the test: A, K, M1 and M2 for the HAP group (RFC 5054
3072-bit MODP modulus, generator 5, SHA-512, "Pair-Setup" / PIN "1111") with
fixed exponents a, b and salt.
"""
import hashlib

N = int(
    "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1"
    "29024E088A67CC74020BBEA63B139B22514A08798E3404DD"
    "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245"
    "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED"
    "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D"
    "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F"
    "83655D23DCA3AD961C62F356208552BB9ED529077096966D"
    "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B"
    "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9"
    "DE2BCBF6955817183995497CEA956AE515D2261898FA0510"
    "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64"
    "ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7"
    "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6B"
    "F12FFA06D98A0864D87602733EC86A64521F2B18177B200C"
    "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB31"
    "43DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF",
    16,
)
H = lambda b: hashlib.sha512(b).digest()
G = 5
USER = b"Pair-Setup"
PIN = b"1111"
SALT = bytes.fromhex("00112233445566778899aabbccddeeff")
A_EXP = int("01" * 32 + "23" * 32, 16) % N
B_EXP = int("45" * 32 + "67" * 32, 16) % N


def mint(value):
    return value.to_bytes((value.bit_length() + 7) // 8 or 1, "big")


def pad(value):
    raw = mint(value)
    return b"\x00" * (384 - len(raw)) + raw


A = pow(G, A_EXP, N)
k = int.from_bytes(H(pad(N) + pad(G)), "big")
x = int.from_bytes(H(mint(int.from_bytes(SALT, "big")) + H(USER + b":" + PIN)), "big")
v = pow(G, x, N)
B = (k * v + pow(G, B_EXP, N)) % N
u = int.from_bytes(H(pad(A) + pad(B)), "big")
S = pow((B - k * v) % N, A_EXP + u * x, N)
assert S == pow((A * pow(v, u, N)) % N, B_EXP, N)
K = H(mint(S))
h_xor = mint(int.from_bytes(H(mint(N)), "big") ^ int.from_bytes(H(mint(G)), "big"))
M1 = H(h_xor + H(USER) + mint(int.from_bytes(SALT, "big")) + mint(A) + mint(B) + K)
M2 = H(mint(A) + M1 + K)

for name, value in (("A", mint(A)), ("K", K), ("M1", M1), ("M2", M2)):
    print(f"{name}={value.hex()}")
