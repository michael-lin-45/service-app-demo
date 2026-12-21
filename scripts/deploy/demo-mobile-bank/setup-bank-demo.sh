#!/usr/bin/env bash
set -euo pipefail
stage="$(cd -- "$(dirname -- "$0")" && pwd)"
root=/opt/mobile-bank-demo
check_only=false
if [[ $# == 1 && "${1:-}" == --check ]]; then check_only=true; elif [[ $# != 0 ]]; then
  echo "Usage: sudo bash setup-bank-demo.sh [--check]" >&2
  exit 2
fi
for command in java nginx systemctl python3 curl sha256sum; do
  command -v "$command" >/dev/null || { echo "Missing deployment dependency: $command" >&2; exit 2; }
done
(cd "$stage" && sha256sum -c SHA256SUMS)
mode="$(cat "$stage/bank-mode")"
case "$mode" in
  spring) sides=(spring) ;;
  jiuwen) sides=(jiuwen) ;;
  dual) sides=(spring jiuwen) ;;
  *) echo 'Invalid bank mode' >&2; exit 2 ;;
esac
required=()
for side in "${sides[@]}"; do
  required+=("bin/run-$side-bank.sh" "systemd/$side-bank.service" "ui-$side/index.html")
  if [[ "$side" == spring ]]; then required+=(spring-bank.jar opentelemetry-javaagent.jar)
  else required+=(workflow-bank.jar); fi
done
for f in "${required[@]}" render-bank.py demo-customer.sqlite config/bank-routing-registry.yml \
    scripts/wealth/db_helper.py scripts/wealth/FUND_PURCHASE/fund_purchase.py; do
  [[ -f "$stage/$f" ]] || { echo "Missing deployable bank artifact: $f" >&2; exit 2; }
done
systemctl show --property=SystemState --value >/dev/null
if $check_only; then
  echo "Bank bundle and host prerequisites verified."
  exit 0
fi
[[ "$(id -u)" == 0 ]] || { echo 'Root is required to install the services.' >&2; exit 2; }

id bankdemo >/dev/null 2>&1 || useradd --system --home-dir "$root" --shell /sbin/nologin bankdemo
group="$(id -gn bankdemo)"
install -d -m 0755 "$root/releases" "$root/config"
install -d -m 0750 -o bankdemo -g "$group" "$root/data" "$root/data/sqlite" "$root/data/jiuwen-bank" "$root/data/p05"
config="$root/config/bank-demo.env"
if [[ ! -f "$config" ]]; then
  install -o root -g "$group" -m 0640 "$stage/env/bank-demo.env.example" "$config"
fi
if [[ ! -e "$root/data/sqlite/demo-customer.sqlite" ]]; then
  install -o bankdemo -g "$group" -m 0600 "$stage/demo-customer.sqlite" "$root/data/sqlite/demo-customer.sqlite"
fi

release="$(mktemp -d "$root/releases/bank-XXXXXXXX")"
chmod 0755 "$release"
cp -a "$stage/." "$release/"
chmod 0755 "$release"/bin/*.sh
set -a
. "$config"
set +a
install -d -m 0755 /etc/nginx/conf.d /etc/nginx/obs-bank.d
python3 "$release/render-bank.py" "$release"
install -m 0644 "$release/bank-demo-site.rendered.conf" /etc/nginx/conf.d/bank-demo-site.conf
# Stop only a previously installed bank unit belonging to this installer when switching modes.
for side in spring jiuwen; do
  unit="$side-bank.service"
  if [[ -f "$stage/systemd/$unit" ]]; then
    install -m 0644 "$stage/systemd/$unit" /etc/systemd/system/
  elif [[ -f "$root/current/systemd/$unit" && -f "/etc/systemd/system/$unit" ]]; then
    [[ "$(sha256sum < "$root/current/systemd/$unit")" == "$(sha256sum < "/etc/systemd/system/$unit")" ]] || { echo "Modified unit $unit" >&2; exit 1; }
    systemctl disable --now "$unit"
    rm -- "/etc/systemd/system/$unit"
  fi
done
ln -s "$release" "$root/.current-$$"
mv -Tf "$root/.current-$$" "$root/current"
nginx -t
systemctl daemon-reload
echo "Installed $release. Configure $config, rerun setup to apply gateway values, and run sudo $root/current/bin/bank-ctl.sh restart."
