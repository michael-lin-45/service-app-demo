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
for f in spring-bank.jar workflow-bank.jar demo-customer.sqlite opentelemetry-javaagent.jar config/bank-routing-registry.yml \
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
python3 - "$release" <<'PY'
import html
import ipaddress
import os
import re
import sys
from pathlib import Path

release = Path(sys.argv[1])
backend = os.environ.get("OBS_BACKEND_URL", "").rstrip("/")
valid_origin = r"https?://(?:[A-Za-z0-9.-]+|\[[0-9a-fA-F:]+\])(?::[0-9]{1,5})?"
if backend and not re.fullmatch(valid_origin, backend):
    raise SystemExit("OBS_BACKEND_URL must be an HTTP(S) origin without a path")
portal = os.environ.get("OBS_PORTAL_URL") or (backend + "/" if backend else "/obs/")
if portal != "/obs/" and not re.fullmatch(valid_origin + r"/?", portal):
    raise SystemExit("OBS_PORTAL_URL must be /obs/ or an HTTP(S) origin")
name_servers = []
for line in Path("/etc/resolv.conf").read_text().splitlines():
    columns = line.split()
    if len(columns) >= 2 and columns[0] == "nameserver":
        ip = ipaddress.ip_address(columns[1])
        name_servers.append(f"[{ip}]" if ip.version == 6 else str(ip))
resolver = "resolver " + " ".join(name_servers) + " valid=30s;" if name_servers else ""
site = (release / "nginx/bank-demo-site.conf").read_text()
site = site.replace("@BANK_DNS_RESOLVER@", resolver)
ca_options = ""
if backend.startswith("https://"):
    ca_paths = [Path("/etc/pki/tls/certs/ca-bundle.crt"), Path("/etc/ssl/certs/ca-certificates.crt")]
    ca_bundle = next((path for path in ca_paths if path.is_file()), None)
    if ca_bundle is None:
        raise SystemExit("HTTPS platform upstream requires a system CA bundle")
    ca_options = f"proxy_ssl_verify on; proxy_ssl_trusted_certificate {ca_bundle};"
site = site.replace("@BANK_UPSTREAM_TLS@", ca_options)
routes = (
    "public/business-events", "public/answer-feedback",
    "ingest/client-timing", "ingest/bound-business-events",
)
for route in routes:
    if backend:
        action = f"set $bank_platform_origin {backend}; proxy_pass $bank_platform_origin/api/v1/{route}$is_args$args;"
    else:
        action = "return 503;"
    site = site.replace(f"@OBS_PROXY:{route}@", action)
(release / "bank-demo-site.rendered.conf").write_text(site)
page = (release / "portal/index.html").read_text()
(release / "portal/index.html").write_text(page.replace("@OBS_PORTAL_URL@", html.escape(portal, quote=True)))
PY
install -m 0644 "$release/bank-demo-site.rendered.conf" /etc/nginx/conf.d/bank-demo-site.conf
install -m 0644 "$stage"/systemd/*.service /etc/systemd/system/
ln -s "$release" "$root/.current-$$"
mv -Tf "$root/.current-$$" "$root/current"
nginx -t
systemctl daemon-reload
echo "Installed $release. Configure $config, rerun setup to apply gateway values, and run sudo $root/current/bin/bank-ctl.sh restart."
