#!/usr/bin/env python3
"""
Build-time fetcher for the MIT-licensed 0c D512 4-bit quantized Zhuyin
candidate reranker (`Funmula/0c-sequence-d512`, `q4/` directory).

Downloads `model.onnx`, `model.onnx.data`, `vocab.json`, and `manifest.json`
into `app/src/main/assets/reranker/` using only Python stdlib, verifies SHA-256
checksums (from manifest.json and pinned revision hashes), and is idempotent
so already-verified files are skipped.
"""

import hashlib
import json
import os
import sys
import tempfile
import urllib.request
from pathlib import Path

REPO_ID = "Funmula/0c-sequence-d512"
REVISION = "main"
BASE_URL = f"https://huggingface.co/{REPO_ID}/resolve/{REVISION}/q4"

FILES = (
    "manifest.json",
    "vocab.json",
    "model.onnx",
    "model.onnx.data",
)

# Pinned SHA-256 hashes published on Funmula/0c-sequence-d512 (q4/, commit d210680)
PINNED_SHA256 = {
    "model.onnx": "82d3ef3c1d23e887390674816bb3517fdb7725211dec7c7f0714029bc4c10c4e",
    "model.onnx.data": "15498b930254ca1c91bd08aa9ba1400f85e6159830a9da664eff995482730ca0",
    "vocab.json": "556dffaffbf4c05211a846dcee55ef735cea68c5754f9bffcc6f9588124172b3",
}


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def download_file(url: str, dest: Path) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    req = urllib.request.Request(
        url,
        headers={"User-Agent": "Zhuyin9GridIME-BuildFetcher/1.0"},
    )
    tmp_fd, tmp_name = tempfile.mkstemp(prefix=dest.name + ".", dir=str(dest.parent))
    tmp_path = Path(tmp_name)
    try:
        with os.fdopen(tmp_fd, "wb") as out, urllib.request.urlopen(req, timeout=180) as resp:
            total = resp.headers.get("Content-Length")
            total_mb = f"{int(total) / (1024 * 1024):.1f} MB" if total and total.isdigit() else "?"
            print(f"Downloading {dest.name} ({total_mb}) from {url} ...", flush=True)
            while True:
                chunk = resp.read(1024 * 1024)
                if not chunk:
                    break
                out.write(chunk)
        tmp_path.replace(dest)
    except Exception:
        if tmp_path.exists():
            tmp_path.unlink(missing_ok=True)
        raise


def load_manifest_hashes(manifest_path: Path) -> dict:
    hashes = dict(PINNED_SHA256)
    if not manifest_path.exists():
        return hashes
    try:
        data = json.loads(manifest_path.read_text(encoding="utf-8"))
        for key in ("model_sha256", "vocab_sha256", "data_sha256"):
            if key in data and isinstance(data[key], str):
                target = {
                    "model_sha256": "model.onnx",
                    "vocab_sha256": "vocab.json",
                    "data_sha256": "model.onnx.data",
                }[key]
                hashes[target] = data[key]
        files_map = data.get("files")
        if isinstance(files_map, dict):
            for fname, meta in files_map.items():
                if isinstance(meta, dict) and isinstance(meta.get("sha256"), str):
                    hashes[fname] = meta["sha256"]
                elif isinstance(meta, str):
                    hashes[fname] = meta
        hashes_map = data.get("sha256")
        if isinstance(hashes_map, dict):
            for fname, digest in hashes_map.items():
                if isinstance(digest, str):
                    hashes[fname] = digest
    except Exception as exc:
        print(f"Warning: could not parse manifest.json hashes ({exc}); using pinned hashes.", file=sys.stderr)
    return hashes


def main() -> int:
    repo_root = Path(__file__).resolve().parent.parent
    out_dir = Path(sys.argv[1]) if len(sys.argv) > 1 else repo_root / "app" / "src" / "main" / "assets" / "reranker"
    out_dir.mkdir(parents=True, exist_ok=True)

    # 1. Fetch manifest.json first so we can verify any hashes declared inside it
    manifest_path = out_dir / "manifest.json"
    if not manifest_path.exists() or manifest_path.stat().st_size == 0:
        download_file(f"{BASE_URL}/manifest.json", manifest_path)
    else:
        print(f"Skipping manifest.json (already present: {manifest_path.stat().st_size} bytes)")

    expected_hashes = load_manifest_hashes(manifest_path)

    # 2. Fetch and verify remaining files
    for fname in FILES:
        if fname == "manifest.json":
            continue
        dest = out_dir / fname
        expected = expected_hashes.get(fname)
        if dest.exists() and dest.stat().st_size > 0:
            if expected:
                actual = sha256_file(dest)
                if actual == expected:
                    print(f"Verified {fname} (SHA-256 OK, skipped download)")
                    continue
                print(f"Checksum mismatch for existing {fname}; re-downloading...", file=sys.stderr)
            else:
                print(f"Skipping {fname} (already present)")
                continue

        download_file(f"{BASE_URL}/{fname}", dest)
        if expected:
            actual = sha256_file(dest)
            if actual != expected:
                dest.unlink(missing_ok=True)
                raise RuntimeError(
                    f"SHA-256 mismatch for {fname}: expected {expected}, got {actual}"
                )
            print(f"Verified {fname} (SHA-256 OK)")

    print(f"All 0c D512-Q4 reranker assets ready in {out_dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
