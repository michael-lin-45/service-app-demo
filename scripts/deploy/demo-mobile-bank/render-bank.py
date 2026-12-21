import html
import ipaddress
import os
import re
import sys
from pathlib import Path

release = Path(sys.argv[1])
mode = (release / "bank-mode").read_text(encoding="utf-8").strip()
if mode not in {"spring", "jiuwen", "dual"}:
    raise SystemExit("Unknown bank mode")
backend = os.environ.get("OBS_BACKEND_URL", "").rstrip("/")
valid_origin = r"https?://(?:[A-Za-z0-9.-]+|\[[0-9a-fA-F:]+\])(?::[0-9]{1,5})?"
if backend and not re.fullmatch(valid_origin, backend):
    raise SystemExit("OBS_BACKEND_URL must be an HTTP(S) origin without a path")
portal = os.environ.get("OBS_PORTAL_URL") or (backend + "/" if backend else "/obs/")
if portal != "/obs/" and not re.fullmatch(valid_origin + r"/?", portal):
    raise SystemExit("OBS_PORTAL_URL must be /obs/ or an HTTP(S) origin")
name_servers = []
resolver_file = Path("/etc/resolv.conf")
for line in (resolver_file.read_text(encoding="utf-8").splitlines() if resolver_file.is_file() else []):
    columns = line.split()
    if len(columns) >= 2 and columns[0] == "nameserver":
        ip = ipaddress.ip_address(columns[1])
        name_servers.append(f"[{ip}]" if ip.version == 6 else str(ip))
resolver = "resolver " + " ".join(name_servers) + " valid=30s;" if name_servers else ""
site = (release / "nginx/bank-demo-site.conf").read_text(encoding="utf-8")
# Only render routes for installed services. Single-stack accounts never depend on Referer.
if mode != "dual":
    inactive = "spring" if mode == "jiuwen" else "jiuwen"
    site = re.sub(r"^    # BEGIN " + inactive + r"$.*?^    # END " + inactive + r"$", "", site,
                  flags=re.M | re.S)
    site = site[site.index("limit_req_zone"):]
    site = site.replace("$bank_demo_accounts", "127.0.0.1:" + ("18090" if mode == "jiuwen" else "18085"))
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
(release / "bank-demo-site.rendered.conf").write_text(site, encoding="utf-8")
page = (release / "portal/index.html").read_text(encoding="utf-8")
if mode != "dual":
    page = "".join(line for line in page.splitlines(keepends=True) if f'href="/{inactive}/"' not in line)
(release / "portal/index.html").write_text(re.sub(r'data-obs-portal href="[^"]*"', lambda _: f'data-obs-portal href="{html.escape(portal, quote=True)}"', page), encoding="utf-8")
