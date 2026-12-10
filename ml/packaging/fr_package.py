#!/usr/bin/env python3
"""Build, sign and check FaceReader model packages (stage R.6, ADR-0022, decision 5).

  fr_package.py sign   --dir PKG --version V --embedding-size N --match-scale S --match-offset O \
                       --file STEP=NAME=CARD ... --key KEY.pem
  fr_package.py verify --dir PKG --public-key PUB.pem

A package is a folder of model files plus manifest.json (format facereader-package/1) and
manifest.sig: an ECDSA P-256 / SHA-256 signature (DER) over the exact manifest bytes. The phone
checks the signature against pinned public keys, then every file's size and SHA-256, and refuses
unlisted files (NativeFaceReader's ModelPackage; the Swift twin).

The signing key never sits in the repository. At release, CI writes it to a temporary file from
Vault (`vault kv get -field=pem secret/facereader/package-signing`) and removes it afterwards;
tests generate a key at test time. Every model needs a card in ml/models/cards/ and an ml/eval
report before it is signed. Red zone: ML lead and security lead.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

FORMAT = "facereader-package/1"
REQUIRED = {"detection", "embedding", "pad", "deepfake"}
OPTIONAL = {"landmarks"}
VERSION = re.compile(r"^[A-Za-z0-9._-]{1,40}$")
NAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
REPO = Path(__file__).resolve().parents[2]


class PackageError(Exception):
    pass


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 16), b""):
            h.update(chunk)
    return h.hexdigest()


def manifest(directory: Path, version: str, embedding_size: int, scale: float, offset: float,
             files: list[tuple[str, str, str]], created: str | None = None, check_cards: bool = True) -> bytes:
    if not VERSION.match(version):
        raise PackageError("version must be 1 to 40 letters, digits, dots, dashes or underscores")
    if not 64 <= embedding_size <= 1024:
        raise PackageError("embedding size must be 64 to 1024")
    if not (scale > 0 and -1 < offset < 1):
        raise PackageError("bad match calibration")
    steps = [s for s, _, _ in files]
    if len(set(steps)) != len(steps) or not REQUIRED <= set(steps) or not set(steps) <= REQUIRED | OPTIONAL:
        raise PackageError(f"steps must be {sorted(REQUIRED)} once each, plus optional {sorted(OPTIONAL)}")
    entries = []
    for step, name, card in files:
        if not NAME.match(name):
            raise PackageError(f"bad file name {name!r}")
        path = directory / name
        if not path.is_file():
            raise PackageError(f"{name} missing")
        if check_cards and not (REPO / card).is_file():
            raise PackageError(f"model card {card} missing: write it before signing")
        entries.append({"step": step, "name": name, "bytes": path.stat().st_size, "sha256": sha256(path), "card": card})
    doc = {
        "format": FORMAT,
        "version": version,
        "created": created or datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "embedding_size": embedding_size,
        "match_scale": scale,
        "match_offset": offset,
        "files": entries,
    }
    return (json.dumps(doc, indent=2, sort_keys=True) + "\n").encode()


def sign(directory: Path, body: bytes, key_pem: bytes) -> None:
    key = serialization.load_pem_private_key(key_pem, password=None)
    if not isinstance(key, ec.EllipticCurvePrivateKey) or key.curve.name != "secp256r1":
        raise PackageError("the signing key must be ECDSA P-256")
    (directory / "manifest.json").write_bytes(body)
    (directory / "manifest.sig").write_bytes(key.sign(body, ec.ECDSA(hashes.SHA256())))


def verify(directory: Path, public_pem: bytes) -> dict:
    body = (directory / "manifest.json").read_bytes()
    sig = (directory / "manifest.sig").read_bytes()
    key = serialization.load_pem_public_key(public_pem)
    try:
        key.verify(sig, body, ec.ECDSA(hashes.SHA256()))
    except InvalidSignature:
        raise PackageError("signature not from this key") from None
    doc = json.loads(body)
    if doc.get("format") != FORMAT:
        raise PackageError("unknown format")
    listed = {"manifest.json", "manifest.sig"}
    for e in doc["files"]:
        path = directory / e["name"]
        if not NAME.match(e["name"]) or not path.is_file() or path.stat().st_size != e["bytes"] or sha256(path) != e["sha256"]:
            raise PackageError(f"{e['name']} missing or changed")
        listed.add(e["name"])
    extra = sorted(p.name for p in directory.iterdir() if p.name not in listed)
    if extra:
        raise PackageError(f"unlisted files {extra}")
    return doc


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = p.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("sign")
    s.add_argument("--dir", type=Path, required=True)
    s.add_argument("--version", required=True)
    s.add_argument("--embedding-size", type=int, required=True)
    s.add_argument("--match-scale", type=float, required=True)
    s.add_argument("--match-offset", type=float, required=True)
    s.add_argument("--file", action="append", required=True, help="STEP=NAME=CARD")
    s.add_argument("--key", type=Path, required=True, help="PEM private key file (from Vault, never committed)")
    s.add_argument("--no-card-check", action="store_true", help="tests only")
    v = sub.add_parser("verify")
    v.add_argument("--dir", type=Path, required=True)
    v.add_argument("--public-key", type=Path, required=True)
    args = p.parse_args(argv)
    try:
        if args.cmd == "sign":
            files = [tuple(f.split("=", 2)) for f in args.file]
            if any(len(f) != 3 for f in files):
                raise PackageError("--file is STEP=NAME=CARD")
            body = manifest(args.dir, args.version, args.embedding_size, args.match_scale, args.match_offset,
                            files, check_cards=not args.no_card_check)
            sign(args.dir, body, args.key.read_bytes())
            print(f"signed {args.dir / 'manifest.json'}")
        else:
            doc = verify(args.dir, args.public_key.read_bytes())
            print(f"ok {doc['version']}")
    except (PackageError, OSError, ValueError) as e:
        print(f"refused: {e}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
