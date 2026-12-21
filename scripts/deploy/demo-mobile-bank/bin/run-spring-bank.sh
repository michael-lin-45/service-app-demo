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
export BANK_INTERACTION_KEY_ID="${SPRING_BANK_INTERACTION_KEY_ID:-${BANK_INTERACTION_KEY_ID:-}}"
export BANK_INTERACTION_KEY="${SPRING_BANK_INTERACTION_KEY:-${BANK_INTERACTION_KEY:-}}"
export BANK_CLIENT_TIMING_KEY_ID="${SPRING_BANK_CLIENT_TIMING_KEY_ID:-${BANK_CLIENT_TIMING_KEY_ID:-}}"
export BANK_CLIENT_TIMING_KEY="${SPRING_BANK_CLIENT_TIMING_KEY:-${BANK_CLIENT_TIMING_KEY:-}}"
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

mkdir -p /opt/mobile-bank-demo/data/sqlite /opt/mobile-bank-demo/data/logs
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

export APP_PROJECT_ROOT=/opt/mobile-bank-demo/current
export WORKFLOW_BANK_ACCOUNT_DB="$ACCOUNT_DB"
# Read the active release's catalog without replacing existing customer accounts.
export WORKFLOW_BANK_PRODUCT_CATALOG_DB=/opt/mobile-bank-demo/current/demo-customer.sqlite
export PYTHONDONTWRITEBYTECODE=1

export OTEL_SDK_DISABLED=true
export OTEL_SERVICE_NAME=mobile-ai-bank-agent
export OTEL_RESOURCE_ATTRIBUTES="system_key=mbank-demo,producer.id=mobile-ai-bank-agent"
export OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf
export OTEL_METRIC_EXPORT_INTERVAL=10000
export OTEL_INSTRUMENTATION_OPENTELEMETRY_API_ENABLED=true
export OTEL_INSTRUMENTATION_MICROMETER_ENABLED=false
export OTEL_PROPAGATORS=tracecontext,baggage
export OTEL_INSTRUMENTATION_RUNTIME_TELEMETRY_ENABLED=false
export MANAGEMENT_OTLP_METRICS_EXPORT_ENABLED=false
if [[ -n "$collector" ]]; then
  export OTEL_SDK_DISABLED=false OTEL_EXPORTER_OTLP_ENDPOINT="$collector"
  export OTEL_TRACES_EXPORTER=otlp OTEL_METRICS_EXPORTER=otlp OTEL_LOGS_EXPORTER=otlp
  export MANAGEMENT_OTLP_METRICS_EXPORT_ENABLED=true MANAGEMENT_OTLP_METRICS_EXPORT_URL="$collector/v1/metrics"
fi

EXTRA_ARGS=()
if [ "${BANK_REDIS_ENABLED:-false}" != "true" ]; then
  EXTRA_ARGS+=(
    --memory.storage.hot=IN_MEMORY
    --spring.data.redis.port=1
    --management.health.redis.enabled=false
  )
fi
EXTRA_ARGS+=(--spring.config.additional-location=file:/opt/mobile-bank-demo/current/config/bank-routing-registry.yml)
if [ -f /opt/mobile-bank-demo/config/application-local.yml ]; then
  EXTRA_ARGS+=(--spring.config.import=optional:file:/opt/mobile-bank-demo/config/application-local.yml)
fi

cd /opt/mobile-bank-demo/current
# shellcheck disable=SC2086
exec java ${SPRING_JVM_OPTS:--Xms256m -Xmx768m -Dfile.encoding=UTF-8} \
  -javaagent:/opt/mobile-bank-demo/current/opentelemetry-javaagent.jar \
  -Djava.net.useSystemProxies=false \
  -jar /opt/mobile-bank-demo/current/spring-bank.jar \
  --server.address=127.0.0.1 \
  --server.port=18085 \
  --spring.profiles.active=local \
  "--memory.sqlite.url=jdbc:sqlite:/opt/mobile-bank-demo/data/sqlite/spring-memory.db" \
  "--workflow.bank.product-catalog.db=$WORKFLOW_BANK_PRODUCT_CATALOG_DB" \
  "--workflow.bank.account.db=$ACCOUNT_DB" \
  --bank.shared-rag.enabled=false \
  --rag.enabled=true \
  "--observability.session.backend-url=$platform" \
  --management.otlp.metrics.export.step=10s \
  "${EXTRA_ARGS[@]}"
