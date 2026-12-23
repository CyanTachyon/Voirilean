#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
TEST_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_DIR="$(cd "$TEST_DIR/.." && pwd)"

mkdir -p "$TEST_DIR/pgdata" "$TEST_DIR/toolchain" "$TEST_DIR/sample-lean-project" "$TEST_DIR/logs"

echo "[setup] Checking Docker daemon..."
if ! docker info >/dev/null 2>&1; then
  if [ "$(uname -s)" = "Darwin" ]; then
    echo "[setup] Starting Docker Desktop..."
    open -a Docker || true
    for i in $(seq 1 90); do
      if docker info >/dev/null 2>&1; then
        echo "[setup] Docker Desktop ready (${i}s)"
        break
      fi
      sleep 1
    done
  fi
fi

if ! docker info >/dev/null 2>&1; then
  echo "[setup] ERROR: Docker daemon is not running" >&2
  exit 1
fi

echo "[setup] Starting isolated PostgreSQL via docker compose..."
docker compose -f "$TEST_DIR/docker-compose.yml" up -d --wait

LEAN_VER="4.16.0"
OS_NAME="$(uname -s)"
ARCH_NAME="$(uname -m)"
if [ "$OS_NAME" = "Darwin" ] && [ "$ARCH_NAME" = "arm64" ]; then
  RELEASE_DIR="lean-${LEAN_VER}-darwin_aarch64"
  ASSET_EXT="tar.zst"
elif [ "$OS_NAME" = "Darwin" ] && [ "$ARCH_NAME" = "x86_64" ]; then
  RELEASE_DIR="lean-${LEAN_VER}-darwin"
  ASSET_EXT="tar.zst"
elif [ "$OS_NAME" = "Linux" ] && [ "$ARCH_NAME" = "aarch64" ]; then
  RELEASE_DIR="lean-${LEAN_VER}-linux_aarch64"
  ASSET_EXT="tar.zst"
elif [ "$OS_NAME" = "Linux" ] && [ "$ARCH_NAME" = "x86_64" ]; then
  RELEASE_DIR="lean-${LEAN_VER}-linux"
  ASSET_EXT="tar.zst"
else
  echo "[setup] ERROR: Unsupported OS/Arch: $OS_NAME $ARCH_NAME" >&2
  exit 1
fi

TOOLCHAIN_BIN="$TEST_DIR/toolchain/$RELEASE_DIR/bin"
ARCHIVE_PATH="$TEST_DIR/toolchain/${RELEASE_DIR}.${ASSET_EXT}"

if [ ! -x "$TOOLCHAIN_BIN/lean" ] || [ ! -x "$TOOLCHAIN_BIN/lake" ]; then
  DOWNLOAD_URL="https://github.com/leanprover/lean4/releases/download/v${LEAN_VER}/${RELEASE_DIR}.${ASSET_EXT}"
  echo "[setup] Downloading standalone Lean ${LEAN_VER} into $ARCHIVE_PATH..."
  rm -rf "$TEST_DIR/toolchain/$RELEASE_DIR" "$ARCHIVE_PATH"
  curl -fL --retry 3 --connect-timeout 20 -o "$ARCHIVE_PATH" "$DOWNLOAD_URL"
  echo "[setup] Extracting Lean ${LEAN_VER} inside $TEST_DIR/toolchain/..."
  zstd -dc "$ARCHIVE_PATH" | tar -xf - -C "$TEST_DIR/toolchain"
  rm -f "$ARCHIVE_PATH"
fi

unset ELAN_HOME || true
echo "[setup] Verifying isolated Lean toolchain:"
"$TOOLCHAIN_BIN/lean" --version
"$TOOLCHAIN_BIN/lake" --version

SAMPLE_DIR="$TEST_DIR/sample-lean-project"
rm -rf "$SAMPLE_DIR"
mkdir -p "$SAMPLE_DIR/src/SampleProj/Specs" "$SAMPLE_DIR/src/SampleProj/Impl" "$SAMPLE_DIR/src/Targets" "$SAMPLE_DIR/test/Test" "$SAMPLE_DIR/docs" "$SAMPLE_DIR/notes"

cat > "$SAMPLE_DIR/lean-toolchain" <<EOF
leanprover/lean4:v${LEAN_VER}
EOF

cat > "$SAMPLE_DIR/lakefile.toml" <<'EOF'
name = "sample_project"
version = "0.1.0"
defaultTargets = ["SampleProj"]

[[lean_lib]]
name = "SampleProj"
srcDir = "src"

[[lean_lib]]
name = "Targets"
srcDir = "src"
EOF

cat > "$SAMPLE_DIR/lake-manifest.json" <<'EOF'
{
  "version": "1.1.0",
  "packagesDir": ".lake/packages",
  "packages": [],
  "lakeDir": ".lake"
}
EOF

cat > "$SAMPLE_DIR/project.toml" <<EOF
id = "sample"
module_root = "SampleProj"
title = "Sample Lean Formalization Project"
lean_toolchain = "leanprover/lean4:v${LEAN_VER}"
layout = "voirilean-v3"
EOF

cat > "$SAMPLE_DIR/OVERVIEW.md" <<'EOF'
# Sample Lean Formalization Project

## Goal
Verify multi-project isolation, inter-project dependencies, GENESIS -> TERMINAL, DAG splitting, rollback preservation, and AxiomAudit.
EOF

cat > "$SAMPLE_DIR/src/SampleProj/Specs/Basic.lean" <<'EOF'
namespace SampleProj.Specs.Basic

def SampleAddProp (n : Nat) : Prop := n + 0 = n

end SampleProj.Specs.Basic
EOF

cat > "$SAMPLE_DIR/src/SampleProj.lean" <<'EOF'
import SampleProj.Specs.Basic
EOF

cat > "$SAMPLE_DIR/test/Test/AxiomAudit.lean" <<'EOF'
import Lean.Elab.Command
import Lean.Util.CollectAxioms
import SampleProj

open Lean Elab Command in
run_cmd do
  let env ← getEnv
  let moduleNames := env.header.moduleNames
  let isProjectMod := moduleNames.map fun modName =>
    let s := modName.toString
    s == "SampleProj" || s.startsWith "SampleProj." || s.startsWith "Targets."
  let mut count : Nat := 0
  for (name, _) in env.constants.toList do
    let some idx := env.getModuleIdxFor? name | continue
    if isProjectMod[idx.toNat]! then
      count := count + 1
      let axs ← collectAxioms name
      let bad := axs.filter fun ax => !(ax == ``propext || ax == ``Classical.choice || ax == ``Quot.sound)
      unless bad.isEmpty do
        throwError "Unapproved axioms in {name}: {bad}"
  if count == 0 then
    throwError "No project declarations were audited"
  logInfo m!"Axiom audit passed: {count} declarations."
EOF

cat > "$SAMPLE_DIR/docs/README.md" <<'EOF'
# Sample Lean Reference Doc

核心公式示例：$\sum_{k=0}^n k = \frac{n(n+1)}{2}$。
EOF

echo "[setup] Running isolated smoke lake build in test/tmp-smoke/..."
SMOKE_DIR="$TEST_DIR/tmp-smoke"
rm -rf "$SMOKE_DIR"
cp -R "$SAMPLE_DIR" "$SMOKE_DIR"
(
  cd "$SMOKE_DIR"
  env -u ELAN_HOME MACOSX_DEPLOYMENT_TARGET="${MACOSX_DEPLOYMENT_TARGET:-14.0}" PATH="$TOOLCHAIN_BIN:$PATH" "$TOOLCHAIN_BIN/lake" build SampleProj
  env -u ELAN_HOME MACOSX_DEPLOYMENT_TARGET="${MACOSX_DEPLOYMENT_TARGET:-14.0}" PATH="$TOOLCHAIN_BIN:$PATH" "$TOOLCHAIN_BIN/lake" env lean test/Test/AxiomAudit.lean
)
rm -rf "$SMOKE_DIR"

echo "[setup] Environment ready (toolchain=$TOOLCHAIN_BIN, pg=127.0.0.1:15432/voirilean)."
