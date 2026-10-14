#!/usr/bin/env bash
# ═══════════════════════════════════════════════════════════════════════
# FEAT-020 验收 —— 构建 + 运行 JUnit 验收测试
#
# 用法:
#   ./run-acceptance.sh                 # 构建全部模块并跑 feat-020（跳过 manual）
#   ./run-acceptance.sh --manual        # 追加 C5 下游故障注入（@Tag manual）
#
# 前置条件:
#   1. 已把 application-intent_local-example.yml 复制为 application-intent_local.yml
#      并填入真实 LLM / Reranker 凭据；
#   2. 被测 agent-core-java ≥ 0.1.14.post1（含 issue #124 修复，见 README）。
# ═══════════════════════════════════════════════════════════════════════

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
cd "$SCRIPT_DIR"

if [ ! -r "application-intent_local.yml" ]; then
  echo "FAIL: copy application-intent_local-example.yml to application-intent_local.yml" >&2
  echo "      and configure both LLM and Reranker credentials." >&2
  exit 1
fi

GROUPS="feat-020"
EXCLUDED="manual"
if [ "${1:-}" = "--manual" ]; then
  EXCLUDED=""
  echo "[INFO] enabling @Tag(manual) cases (C5 fault injection kills balance-agent)"
fi

echo "[1/2] Build all modules (five fat jars + test compilation)"
mvn -q clean package -DskipTests

echo "[2/2] Run acceptance tests (groups=${GROUPS}, excludedGroups=${EXCLUDED})"
mvn -q -Pexample-acceptance -pl acceptance-tests -am test \
  -Dgroups="$GROUPS" \
  -DexcludedGroups="$EXCLUDED"

echo "All FEAT-020 acceptance scenarios passed."
