#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

JAVA_BIN=""
if [ -f "$SCRIPT_DIR/jre/bin/java" ]; then
  JAVA_BIN="$SCRIPT_DIR/jre/bin/java"
elif [ -f "$SCRIPT_DIR/jre/Contents/Home/bin/java" ]; then
  JAVA_BIN="$SCRIPT_DIR/jre/Contents/Home/bin/java"
elif [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
  JAVA_BIN="$JAVA_HOME/bin/java"
elif command -v java >/dev/null 2>&1; then
  JAVA_BIN="$(command -v java)"
fi

if [ -z "$JAVA_BIN" ]; then
  echo "[Voirilean] 未找到 Java 17 运行时。请使用内置 OpenJDK 17 JRE 的完整包，或先安装 OpenJDK 17。" >&2
  exit 1
fi

if [ ! -x "$JAVA_BIN" ]; then
  chmod +x "$JAVA_BIN" 2>/dev/null || true
fi
for helper in "$SCRIPT_DIR/jre/lib/jspawnhelper" "$SCRIPT_DIR/jre/Contents/Home/lib/jspawnhelper"; do
  if [ -f "$helper" ] && [ ! -x "$helper" ]; then
    chmod +x "$helper" 2>/dev/null || true
  fi
done

if [ "$(uname -s 2>/dev/null)" = "Darwin" ] && [ -z "${MACOSX_DEPLOYMENT_TARGET:-}" ]; then
  export MACOSX_DEPLOYMENT_TARGET="14.0"
fi

JAR_FILE="$SCRIPT_DIR/voirilean.jar"
NEW_JAR_FILE="$SCRIPT_DIR/{{STAGED_JAR_NAME}}"
BAK_JAR_FILE="$SCRIPT_DIR/{{BACKUP_JAR_NAME}}"
export {{WORKER_LAUNCHER_ENV}}="1"
export {{WORKER_JAR_ENV}}="$JAR_FILE"

apply_staged_jar() {
  if [ -f "$JAR_FILE" ]; then
    cp -f "$JAR_FILE" "$BAK_JAR_FILE" 2>/dev/null || true
  fi
  mv -f "$NEW_JAR_FILE" "$JAR_FILE"
}

while true; do
  if [ -f "$NEW_JAR_FILE" ]; then
    echo "[Voirilean] Applying staged worker update ({{STAGED_JAR_NAME}} -> voirilean.jar)..."
    apply_staged_jar
  fi

  set +e
  "$JAVA_BIN" -jar "$JAR_FILE" worker -config "$SCRIPT_DIR/worker.yaml" -workDir "$SCRIPT_DIR" "$@"
  EXIT_CODE=$?
  set -e

  if [ "$EXIT_CODE" -eq {{SELF_UPDATE_EXIT_CODE}} ]; then
    if [ ! -f "$NEW_JAR_FILE" ]; then
      echo "[Voirilean] 节点请求自动更新重启 (exit {{SELF_UPDATE_EXIT_CODE}})，但未找到 {{STAGED_JAR_NAME}}，已停止。" >&2
      exit 1
    fi
    echo "[Voirilean] 检测到节点自动更新 (exit {{SELF_UPDATE_EXIT_CODE}})，正在替换 voirilean.jar 并重启..."
    apply_staged_jar
    continue
  fi

  exit "$EXIT_CODE"
done
