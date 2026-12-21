"""Generate a disposable localhost TLS fixture in Maven output. Never ship the private key."""
from pathlib import Path
import subprocess

module = Path(__file__).resolve().parents[2] / (
    "demo/mobile-bank-jiuwen-java/upstream/fast-intent-versatile-routing-demo")
target = module / "target/test-classes"
if not target.is_dir() or not target.resolve().is_relative_to(module.resolve()):
    raise SystemExit("Run Maven test-compile first and use a local target directory")
store = target / "versatile-localhost.p12"
if store.exists() or store.is_symlink():
    raise SystemExit("Refusing to replace a fixture")
subprocess.run(["keytool", "-genkeypair", "-alias", "localhost", "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost", "-validity", "2", "-keyalg", "RSA",
                "-storetype", "PKCS12", "-keystore", str(store), "-storepass", "changeit"], check=True)
