#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -lt 2 ]; then
  echo "Usage: $0 <lean-project-dir> <output-runtime-lock-json>" >&2
  exit 1
fi

PROJECT_DIR="$(cd "$1" && pwd)"
OUT_FILE="$2"

python3 - "$PROJECT_DIR" "$OUT_FILE" <<'PY'
import hashlib
import json
import os
import subprocess
import sys
from pathlib import Path

project = Path(sys.argv[1])
out_file = Path(sys.argv[2])

def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()

toolchain_file = project / "lean-toolchain"
manifest_file = project / "lake-manifest.json"
lakefile_toml = project / "lakefile.toml"
lakefile_lean = project / "lakefile.lean"

if not toolchain_file.is_file() or not manifest_file.is_file():
    raise SystemExit("Missing lean-toolchain or lake-manifest.json in project dir")

lakefile = lakefile_toml if lakefile_toml.is_file() else lakefile_lean
if not lakefile.is_file():
    raise SystemExit("Missing lakefile.toml or lakefile.lean in project dir")

manifest = json.loads(manifest_file.read_text(encoding="utf-8"))
packages = []
for pkg in manifest.get("packages", []):
    packages.append({
        "name": pkg.get("name"),
        "rev": pkg.get("rev"),
        "type": pkg.get("type"),
    })
packages.sort(key=lambda x: str(x["name"]))

payload = {
    "version": 1,
    "leanToolchain": toolchain_file.read_text(encoding="utf-8").strip(),
    "leanToolchainSha256": sha256_file(toolchain_file),
    "lakeManifestSha256": sha256_file(manifest_file),
    "lakefileName": lakefile.name,
    "lakefileSha256": sha256_file(lakefile),
    "packages": packages,
    "allowedAxioms": ["propext", "Classical.choice", "Quot.sound"],
}

out_file.parent.mkdir(parents=True, exist_ok=True)
out_file.write_text(json.dumps(payload, indent=2, sort_keys=True) + "\n", encoding="utf-8")
print(f"Wrote {out_file} (sha256={sha256_file(out_file)})")
PY
