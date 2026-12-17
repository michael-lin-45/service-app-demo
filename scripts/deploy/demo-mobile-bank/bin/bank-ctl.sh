#!/usr/bin/env bash
set -euo pipefail

set -a
. /opt/mobile-bank-demo/config/bank-demo.env
set +a
gateway="${BANK_GATEWAY_URL:-http://127.0.0.1}"
gateway="${gateway%/}"
units=(spring-bank.service jiuwen-bank.service)
check() {
  local unit
  systemctl is-active --quiet nginx.service || return 1
  for unit in "${units[@]}"; do
    systemctl is-active --quiet "$unit" || return 1
    [[ "$(systemctl show -p NRestarts --value "$unit")" == 0 ]] || return 1
  done
  curl -fsS --max-time 5 "$gateway/spring/" >/dev/null &&
  curl -fsS --max-time 5 "$gateway/jiuwen/" >/dev/null &&
  curl -fsS --max-time 5 "$gateway/api/bank/runtime-info" >/dev/null &&
  curl -fsS --max-time 5 "$gateway/api/jiuwen/workflow-bank/runtime-info" >/dev/null
}
verify() {
  local deadline=$((SECONDS + 240))
  until check; do
    if ((SECONDS >= deadline)); then echo 'Bank readiness failed' >&2; exit 1; fi
    sleep 2
  done
  sleep 15
  check
  echo 'Bank readiness verified twice'
}
case "${1:-verify}" in
  verify) verify ;;
  start|restart)
    nginx -t
    systemctl start nginx.service
    systemctl reload nginx.service
    systemctl "$1" "${units[@]}"
    verify ;;
  stop) systemctl stop "${units[@]}" ;;
  *) echo 'Usage: bank-ctl.sh {start|restart|stop|verify}' >&2; exit 2 ;;
esac
