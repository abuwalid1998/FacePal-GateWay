import subprocess
import sys
from pathlib import Path

import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec

TOOL = Path(__file__).with_name("fr_package.py")
sys.path.insert(0, str(TOOL.parent))
import fr_package  # noqa: E402

CARD = "ml/models/cards/TEMPLATE.md"
FILES = [("detection", "det.tflite", CARD), ("embedding", "emb.tflite", CARD),
         ("pad", "pad.tflite", CARD), ("deepfake", "df.tflite", CARD)]


def keypair(tmp: Path, name: str):
    """Generated at test time, never committed (CLAUDE.md)."""
    key = ec.generate_private_key(ec.SECP256R1())
    priv = tmp / f"{name}.pem"
    pub = tmp / f"{name}.pub.pem"
    priv.write_bytes(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                       serialization.NoEncryption()))
    pub.write_bytes(key.public_key().public_bytes(serialization.Encoding.PEM,
                                                  serialization.PublicFormat.SubjectPublicKeyInfo))
    return priv, pub


@pytest.fixture
def package(tmp_path):
    d = tmp_path / "pkg"
    d.mkdir()
    for _, name, _ in FILES:
        (d / name).write_bytes(name.encode() * 100)
    priv, pub = keypair(tmp_path, "release")
    body = fr_package.manifest(d, "fr-1.0.0", 512, 14.0, 0.55, FILES)
    fr_package.sign(d, body, priv.read_bytes())
    return d, pub, tmp_path


def test_a_signed_package_verifies(package):
    d, pub, _ = package
    assert fr_package.verify(d, pub.read_bytes())["version"] == "fr-1.0.0"


def test_a_changed_model_file_is_refused(package):
    d, pub, _ = package
    (d / "emb.tflite").write_bytes(b"swapped")
    with pytest.raises(fr_package.PackageError, match="emb.tflite"):
        fr_package.verify(d, pub.read_bytes())


def test_another_key_is_refused(package):
    d, _, tmp = package
    _, other = keypair(tmp, "other")
    with pytest.raises(fr_package.PackageError, match="signature"):
        fr_package.verify(d, other.read_bytes())


def test_an_unlisted_file_is_refused(package):
    d, pub, _ = package
    (d / "extra.bin").write_bytes(b"x")
    with pytest.raises(fr_package.PackageError, match="unlisted"):
        fr_package.verify(d, pub.read_bytes())


def test_a_model_without_a_card_is_not_signed(tmp_path):
    d = tmp_path / "pkg"
    d.mkdir()
    for _, name, _ in FILES:
        (d / name).write_bytes(b"m")
    files = [(s, n, "ml/models/cards/none.md") for s, n, _ in FILES]
    with pytest.raises(fr_package.PackageError, match="card"):
        fr_package.manifest(d, "fr-1.0.0", 512, 14.0, 0.55, files)


def test_every_required_step_is_needed(tmp_path):
    d = tmp_path / "pkg"
    d.mkdir()
    (d / "det.tflite").write_bytes(b"m")
    with pytest.raises(fr_package.PackageError, match="steps"):
        fr_package.manifest(d, "fr-1.0.0", 512, 14.0, 0.55, FILES[:1])


def test_cli_round_trip(package):
    d, pub, tmp = package
    priv, pub2 = keypair(tmp, "cli")
    (d / "manifest.json").unlink()
    (d / "manifest.sig").unlink()
    args = ["sign", "--dir", str(d), "--version", "fr-1.0.1", "--embedding-size", "512", "--match-scale", "14",
            "--match-offset", "0.55", "--key", str(priv)]
    for s, n, c in FILES:
        args += ["--file", f"{s}={n}={c}"]
    assert subprocess.run([sys.executable, str(TOOL), *args]).returncode == 0
    ok = subprocess.run([sys.executable, str(TOOL), "verify", "--dir", str(d), "--public-key", str(pub2)])
    assert ok.returncode == 0
    bad = subprocess.run([sys.executable, str(TOOL), "verify", "--dir", str(d), "--public-key", str(pub)],
                         capture_output=True, text=True)
    assert bad.returncode == 1 and "refused" in bad.stderr
