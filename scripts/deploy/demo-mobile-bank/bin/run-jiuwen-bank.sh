#!/usr/bin/env bash
set -euo pipefail

ENV_FILE="${BANK_DEMO_ENV:-/opt/mobile-bank-demo/config/bank-demo.env}"
if [ -f "$ENV_FILE" ]; then
  set -a
  # shellcheck disable=SC1090
  . "$ENV_FILE"
  set +a
fi

unset HTTP_PROXY HTTPS_PROXY ALL_PROXY http_proxy https_proxy all_proxy
export BANK_INTERACTION_KEY_ID="${JIUWEN_BANK_INTERACTION_KEY_ID:-${BANK_INTERACTION_KEY_ID:-}}"
export BANK_INTERACTION_KEY="${JIUWEN_BANK_INTERACTION_KEY:-${BANK_INTERACTION_KEY:-}}"
export BANK_CLIENT_TIMING_KEY_ID="${JIUWEN_BANK_CLIENT_TIMING_KEY_ID:-${BANK_CLIENT_TIMING_KEY_ID:-}}"
export BANK_CLIENT_TIMING_KEY="${JIUWEN_BANK_CLIENT_TIMING_KEY:-${BANK_CLIENT_TIMING_KEY:-}}"
platform="${OBS_BACKEND_URL:-}"
platform="${platform%/}"
collector="${OTEL_EXPORTER_OTLP_ENDPOINT:-}"
collector="${collector%/}"
grpc="${BANK_OTLP_GRPC_ENDPOINT:-}"
export LOGGING_FILE_PATH=/opt/mobile-bank-demo/data/logs
if [[ -n "$platform" && -z "${OBS_INGEST_TOKEN:-}" ]]; then
  echo "Configure the platform ingestion credential when OBS_BACKEND_URL is set." >&2
  exit 2
fi

for req in LLM_BASE_URL LLM_API_KEY LLM_MODEL_NAME; do
  if [ -z "${!req:-}" ] || [[ "${!req}" == replace-with-* ]] || [[ "${!req}" == https://replace-with-* ]]; then
    echo "ERR: $req 未填写有效值（请编辑 $ENV_FILE）" >&2
    exit 2
  fi
done

JAR_PATH=/opt/mobile-bank-demo/current/workflow-bank.jar
if [ ! -f "$JAR_PATH" ]; then
  echo "ERR: 找不到 $JAR_PATH" >&2
  exit 2
fi
BANK_SHA="$(sha256sum "$JAR_PATH" | awk '{print toupper($1)}')"

mkdir -p /opt/mobile-bank-demo/data/sqlite /opt/mobile-bank-demo/data/jiuwen-bank /opt/mobile-bank-demo/data/p05 /opt/mobile-bank-demo/data/logs
ACCOUNT_DB=/opt/mobile-bank-demo/data/sqlite/demo-customer.sqlite
[[ -f "$ACCOUNT_DB" ]] || { echo "Missing account seed: $ACCOUNT_DB" >&2; exit 2; }

SPRING_APPLICATION_JSON="$(python3 - <<'PY'
import json, os
k_name = "api-key"
role_cfg = {
    "base-url": os.environ["LLM_BASE_URL"].rstrip("/"),
    "model": os.environ["LLM_MODEL_NAME"],
}
role_cfg[k_name] = os.environ["LLM_API_KEY"]
roles = [
    "domain", "context", "intent", "param-extract", "chat", "wealth-interpret",
    "decompose", "orch-planner", "orch", "wealth-purchase", "wealth-recommend",
]
print(json.dumps({"models": {r: role_cfg for r in roles}}, ensure_ascii=False, separators=(",", ":")))
PY
)"
export SPRING_APPLICATION_JSON

export WORKFLOW_BANK_INGEST_TOKEN="${OBS_INGEST_TOKEN:-}"
export WORKFLOW_BANK_ACCOUNT_DB="$ACCOUNT_DB"
# Read the active release's catalog without replacing existing customer accounts.
export WORKFLOW_BANK_PRODUCT_CATALOG_DB=/opt/mobile-bank-demo/current/demo-customer.sqlite
export WORKFLOW_BANK_ACCOUNT_CUSTOMER="${WORKFLOW_BANK_ACCOUNT_CUSTOMER:-沈砚}"
export WORKFLOW_BANK_ACCOUNT_DEFAULT_ACCOUNT="${WORKFLOW_BANK_ACCOUNT_DEFAULT_ACCOUNT:-ACC_SHEN_01}"
# The Java sender creates its journal exclusively. Keep previous runs for drain diagnostics.
trace_sender_dir="$(mktemp -d /opt/mobile-bank-demo/data/jiuwen-bank/trace-sender.XXXXXXXX)"
export WORKFLOW_BANK_TRACE_SENDER_RUN="${trace_sender_dir##*/}"
export WORKFLOW_BANK_TRACE_SENDER_SCOPE="DEMO"
export WORKFLOW_BANK_TRACE_SENDER_JOURNAL="$trace_sender_dir/trace-sender.jsonl"
export OBS_DEMO_REASONING_PERSIST_RAW=false

metrics_enabled=false
metrics_url=
if [[ -n "$collector" && -n "$platform" ]]; then
  metrics_enabled=true
  metrics_url="$collector/v1/metrics"
  export OTEL_EXPORTER_OTLP_LOGS_ENDPOINT="$collector/v1/logs"
  export OTEL_EXPORTER_OTLP_LOGS_PROTOCOL=http/protobuf
fi
platform_enabled=false
local_demo=true
if [[ -n "$platform" ]]; then
  platform_enabled=true
  local_demo=false
else
  grpc=
  unset WORKFLOW_BANK_INGEST_TOKEN OTEL_EXPORTER_OTLP_ENDPOINT
fi

BANK_SYSTEM=mobile-bank-jiuwen-java
BANK_PRODUCER=mobile-bank-jiuwen-java-workflow

EXTRA_CFG="file:/opt/mobile-bank-demo/current/config/bank-routing-registry.yml,optional:file:/opt/mobile-bank-demo/config/"

cd /opt/mobile-bank-demo/current
export APP_PROJECT_ROOT="$PWD"
# shellcheck disable=SC2086
exec java ${JIUWEN_JVM_OPTS:--Xms256m -Xmx768m -Dfile.encoding=UTF-8} \
  "-Dworkflow.bank.product-catalog.db=$WORKFLOW_BANK_PRODUCT_CATALOG_DB" \
  "-Dworkflow.bank.account.db=$ACCOUNT_DB" \
  "-Dworkflow.bank.purchase.python=$(command -v python3)" \
  -Djava.net.useSystemProxies=false \
  -jar "$JAR_PATH" \
  "--spring.config.additional-location=$EXTRA_CFG" \
  --spring.profiles.active=local \
  --spring.main.sources=com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.logs.JavaExecutionLogAutoConfiguration \
  "--openjiuwen.service.otel.logs.enabled=$metrics_enabled" \
  "--openjiuwen.service.otel.service-name=$BANK_PRODUCER" \
  "--spring.application.name=$BANK_PRODUCER" \
  --server.address=127.0.0.1 \
  --server.port=18090 \
  --workflow.bank.data-dir=/opt/mobile-bank-demo/data/jiuwen-bank \
  "--workflow.bank.closure-fingerprint=$BANK_SHA" \
  --workflow.bank.p05-evidence-dir=/opt/mobile-bank-demo/data/p05 \
  --workflow.bank.execution-mode=agent \
  --workflow.bank.products.local=true \
  "--workflow.bank.owner-registered=$platform_enabled" \
  "--workflow.bank.platform-base-url=$platform" \
  "--workflow.bank.otlp.endpoint=$grpc" \
  --workflow.bank.trace.sample-rate=1.0 \
  "--workflow.bank.input-execution.observation-enabled=$platform_enabled" \
  "--workflow.bank.business-result-capture.enabled=$platform_enabled" \
  "--bank.business-result.recommendation-v1-enabled=$platform_enabled" \
  "--workflow.bank.logs.enabled=$metrics_enabled" \
  "--workflow.bank.session-observation.enabled=$platform_enabled" \
  "--workflow.bank.local-demo.business-enabled=$local_demo" \
  --bank.provider-stream-message.enabled=true \
  '--workflow.bank.model.api-base=${models.chat.base-url}' \
  '--workflow.bank.model.api-key=${models.chat.api-key}' \
  '--workflow.bank.model.name=${models.chat.model}' \
  --workflow.bank.model.enable-thinking=false \
  --models.thinking.roles.param-extract=false \
  --models.thinking.roles.wealth-interpret=false \
  "--workflow.bank.genai-metrics.enabled=$metrics_enabled" \
  "--workflow.bank.native-metrics.enabled=$metrics_enabled" \
  "--workflow.bank.server-turn-metrics.enabled=$metrics_enabled" \
  --logging.level.root=WARN \
  --bank.genai-metrics.source-version=GENAI_MODEL_V1 \
  "--bank.genai-metrics.system-key=$BANK_SYSTEM" \
  "--bank.genai-metrics.service-name=$BANK_PRODUCER" \
  "--bank.genai-metrics.producer-id=$BANK_PRODUCER" \
  "--bank.genai-metrics.endpoint=$metrics_url" \
  --bank.native-metrics.source-version=BANK_AGENT_TOOL_V1 \
  "--bank.native-metrics.system-key=$BANK_SYSTEM" \
  "--bank.native-metrics.service-name=$BANK_PRODUCER" \
  "--bank.native-metrics.producer-id=$BANK_PRODUCER" \
  "--bank.native-metrics.endpoint=$metrics_url" \
  --bank.native-metrics.interval-ms=10000 \
  --bank.native-metrics.freshness-ms=30000 \
  --bank.native-metrics.timeout-ms=5000 \
  --workflow.bank.server-turn-metrics.source-version=WORKFLOW_SERVER_TURN_V1 \
  "--workflow.bank.server-turn-metrics.system-key=$BANK_SYSTEM" \
  "--workflow.bank.server-turn-metrics.service-name=$BANK_PRODUCER" \
  "--workflow.bank.server-turn-metrics.producer-id=$BANK_PRODUCER" \
  "--workflow.bank.server-turn-metrics.endpoint=$metrics_url" \
  --workflow.bank.server-turn-metrics.interval-ms=10000 \
  --workflow.bank.server-turn-metrics.freshness-ms=30000 \
  --workflow.bank.server-turn-metrics.timeout-ms=5000
