"""Install local Python dependencies and run the demo services."""

import argparse
import json
import os
import socket
import subprocess
import sys
import time
import venv
from decimal import Decimal, InvalidOperation
from http.client import HTTPConnection, HTTPException
from pathlib import Path

from release_assets import verify_contextual_report, verify_graph_report, verify_report_versions, verify_window_report, verify_window_hybrid_report


ROOT = Path(__file__).resolve().parents[1]
VENV = ROOT / ".venv"
PYTHON = VENV / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
GRADLE = ROOT / "server" / ("gradlew.bat" if os.name == "nt" else "gradlew")


def stop(process: subprocess.Popen | None) -> None:
    if process is None or process.poll() is not None:
        return
    process.terminate()
    try:
        process.wait(timeout=10)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait()


def check_ports(ports: list[int]) -> None:
    for port in ports:
        with socket.socket() as probe:
            try:
                probe.bind(("127.0.0.1", port))
            except OSError as error:
                raise RuntimeError(f"Cannot start demo: local port {port} is unavailable") from error


def read_health(port: int) -> dict:
    # Query only the loopback service; do not follow redirects or inherit a proxy.
    connection = HTTPConnection("127.0.0.1", port, timeout=1)
    try:
        connection.request("GET", "/health")
        response = connection.getresponse()
        if response.status != 200:
            return {}
        health = json.loads(response.read(8192))
        return health if isinstance(health, dict) else {}
    finally:
        connection.close()


def require_running(process: subprocess.Popen, port: int) -> None:
    if process.poll() is not None:
        raise RuntimeError(f"Model service on port {port} exited with code {process.returncode}")


def wait_for_model(process, port: int, expected: dict[str, str] | str) -> None:
    card = isinstance(expected, str)
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        require_running(process, port)
        try:
            health = read_health(port)
        except (OSError, HTTPException, ValueError):
            health = {}
        if health.get("phase" if card else "status") == ("ready" if card else "ok"):
            if health.get("manifestSha256" if card else "models") != expected:
                raise RuntimeError(f"Model identity mismatch on port {port}")
            require_running(process, port)
            return
        time.sleep(0.25)
    raise RuntimeError(f"Model service on port {port} did not become ready within 30 seconds")


def report_version(name: str) -> str:
    report = ROOT / "reports" / f"{name}.json"
    return json.loads(report.read_text(encoding="utf-8"))["model_version"]


def card_manifest_sha() -> str:
    contract = ROOT / "server/src/main/resources/model-contracts/card-fiveclass-v1.json"
    return json.loads(contract.read_text(encoding="utf-8"))["identities"]["manifestSha256"]


def verify_assets(experimental_bank_v2: bool, preview: bool) -> dict[str, str]:
    for required in (
        ROOT / "models" / "card_baseline.skops",
        ROOT / "models" / "bank_baseline.skops",
        ROOT / "models" / "bank_contextual_v1.skops",
        ROOT / "reports" / "card_baseline.json",
        ROOT / "reports" / "bank_baseline.json",
        ROOT / "reports" / "bank_contextual_v1.json",
        ROOT / "reports" / "card_baseline_audit.json",
        ROOT / "reports" / "bank_baseline_audit.json",
        ROOT / "reports" / "threshold_tradeoff.json",
        ROOT / "reports" / "demo_transactions.json",
        ROOT / "reports" / "bank_demo_transactions.json",
    ):
        if not required.is_file():
            raise FileNotFoundError(f"Required demo file is missing: {required}")
    verify_report_versions()
    versions = {
        "card": report_version("card_baseline"),
        "bank": report_version("bank_baseline"),
        "bank_contextual": verify_contextual_report()["model_version"],
    }
    if preview:
        versions["bank_closed_window_xgb_preview"] = report_version("bank_closed_window_xgb_preview")
    graph_files = [ROOT / "models" / "bank_contextual_v2_candidate.skops", ROOT / "reports" / "bank_contextual_v2_candidate.json"]
    if any(path.exists() for path in graph_files) or experimental_bank_v2:
        versions["bank_contextual_v2"] = verify_graph_report()["model_version"]
    window_files = [ROOT / "models" / "bank_closed_window.skops", ROOT / "reports" / "bank_closed_window.json"]
    if any(path.exists() for path in window_files) or experimental_bank_v2:
        versions["bank_closed_window"] = verify_window_report()["model_version"]
    if any((ROOT / path).exists() for path in ("models/bank_concurrent_specialist.skops", "reports/bank_closed_window_hybrid.json")):
        versions["bank_closed_window_hybrid"] = verify_window_hybrid_report()["model_version"]
    return versions


def configure_alert_thresholds(parser: argparse.ArgumentParser, args: argparse.Namespace, env: dict[str, str]) -> None:
    """Resolve CLI > explicit environment variable > Spring alias before starting any services."""
    for domain, override in (("CARD", args.card_alert_threshold), ("BANK", args.bank_alert_threshold)):
        key = f"FRAUD_ALERT_{domain}_THRESHOLD"
        alias = f"FRAUD_ALERT_{domain}THRESHOLD"
        if override is None:
            source = key if env.get(key, "").strip() else alias
            raw = env.get(source, "").strip()
        else:
            source = f"--{domain.lower()}-alert-threshold"
            raw = override.strip()
        env.pop(alias, None)
        if override is None and not raw:
            continue  # Empty environment settings select the model's default policy.

        try:
            threshold = Decimal(raw)
        except InvalidOperation:
            threshold = Decimal("NaN")
        # Python accepts underscores and non-ASCII digits that Kotlin's toDoubleOrNull does not.
        if not raw.isascii() or "_" in raw or not threshold.is_finite() or not 0 <= threshold <= 1:
            parser.error(f"{source} must be a finite decimal in [0, 1]")
        if 0 < threshold < 1 and not 0 < float(threshold) < 1:
            parser.error(f"{source} rounds to 0 or 1 at double precision")
        env[key] = raw


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--web-port", type=int, default=8080)
    parser.add_argument("--model-port", type=int, default=8001)
    parser.add_argument("--card-model-port", type=int, default=18081)
    ledger = parser.add_mutually_exclusive_group()
    ledger.add_argument("--card-seed-manifest", type=Path, help="Enable card TabM with a local reference manifest and a separate demo database")
    ledger.add_argument("--preview", action="store_true", help="Enable dataset replay using a separate persistent local preview ledger")
    parser.add_argument("--card-alert-threshold", help="Card TabM alert threshold for new decisions (finite decimal, 0 to 1)")
    parser.add_argument("--bank-alert-threshold", help="Contextual bank alert threshold for new decisions (finite decimal, 0 to 1)")
    parser.add_argument("--experimental-bank-v2", action="store_true", help="Enable graph-context research candidate; this does not certify release readiness")
    parser.add_argument("--skip-install", action="store_true", help="Use the existing virtual environment without contacting pip")
    parser.add_argument("--offline", action="store_true", help="Use cached Gradle dependencies only")
    args = parser.parse_args()
    ports = [args.web_port, args.model_port]
    if args.card_seed_manifest is not None:
        ports.append(args.card_model_port)
    if any(not 1 <= port <= 65535 for port in ports) or len(set(ports)) != len(ports):
        parser.error("active service ports must be distinct and in [1, 65535]")
    child_env = os.environ.copy()
    configure_alert_thresholds(parser, args, child_env)
    if args.card_seed_manifest is not None:
        args.card_seed_manifest = args.card_seed_manifest.resolve(strict=True)
    if args.preview:
        args.experimental_bank_v2 = True
    check_ports(ports)
    versions = verify_assets(args.experimental_bank_v2, args.preview)
    manifest_sha = card_manifest_sha() if args.card_seed_manifest is not None else None
    if not PYTHON.is_file():
        if args.skip_install:
            raise FileNotFoundError("--skip-install requires an existing .venv; run without it for initial setup")
        venv.create(VENV, with_pip=True)
    if not args.skip_install:
        dependency_file = "requirements-preview.txt" if args.preview else "requirements.txt"
        subprocess.run([str(PYTHON), "-m", "pip", "install", "-r", str(ROOT / dependency_file)], check=True)

    # check_release imports serve_model, so both must load the same model set as the dashboard.
    child_env["FRAUD_DASHBOARD_PREVIEW"] = "true" if args.preview else "false"
    # Only the explicit card launch may seed an initial history. Spring also accepts
    # environment spellings with dashes removed from card-calendar / card-fiveclass.
    for key in (
        "FRAUD_DASHBOARDPREVIEW", "FRAUD_BANKV2CANDIDATEENABLED", "FRAUD_MODELURL",
        "FRAUD_CARDCALENDAR_ENABLED", "FRAUD_CARDFIVECLASS_ENABLED",
        "FRAUD_CARD_CALENDAR_SEED_MANIFEST", "FRAUD_CARDCALENDAR_SEEDMANIFEST",
    ):
        child_env.pop(key, None)
    child_env["FRAUD_BANK_V2_CANDIDATE_ENABLED"] = "true" if args.experimental_bank_v2 else "false"
    child_env["FRAUD_CARD_CALENDAR_ENABLED"] = "false"
    child_env["FRAUD_CARD_FIVECLASS_ENABLED"] = "false"
    subprocess.run([str(PYTHON), str(ROOT / "scripts" / "check_release.py")], check=True, env=child_env)
    # Initial dependency installation may have taken long enough for a port to be reused.
    check_ports(ports)
    model = None
    card_model = None
    server = None
    try:
        model = subprocess.Popen(
            [str(PYTHON), str(ROOT / "scripts" / "serve_model.py"), "--port", str(args.model_port)],
            cwd=ROOT,
            env=child_env,
        )
        wait_for_model(model, args.model_port, versions)
        environment = child_env.copy()
        environment["SERVER_PORT"] = str(args.web_port)
        environment["FRAUD_MODEL_URL"] = f"http://127.0.0.1:{args.model_port}"
        if args.preview or args.card_seed_manifest is not None:
            # A pool-specific URL otherwise overrides the selected isolated H2 ledger.
            environment.pop("SPRING_DATASOURCE_HIKARI_JDBCURL", None)
            environment.pop("SPRING_DATASOURCE_HIKARI_JDBC_URL", None)
        if args.preview:
            environment["SPRING_DATASOURCE_URL"] = "jdbc:h2:file:./runtime/dashboard-preview;DB_CLOSE_ON_EXIT=FALSE"
        if args.card_seed_manifest is not None:
            card_model = subprocess.Popen(
                [str(PYTHON), "-B", str(ROOT / "scripts" / "serve_card_fiveclass.py"), "--port", str(args.card_model_port)],
                cwd=ROOT,
                env=child_env,
            )
            wait_for_model(card_model, args.card_model_port, manifest_sha)
            require_running(model, args.model_port)
            environment.pop("FRAUD_CARDFIVECLASS_MODELURL", None)
            environment["FRAUD_CARD_FIVECLASS_ENABLED"] = "true"
            environment["FRAUD_CARD_FIVECLASS_MODEL_URL"] = f"http://127.0.0.1:{args.card_model_port}"
            environment["FRAUD_CARD_CALENDAR_SEED_MANIFEST"] = str(args.card_seed_manifest)
            environment["SPRING_DATASOURCE_URL"] = "jdbc:h2:file:./runtime/dashboard-integrated;DB_CLOSE_ON_EXIT=FALSE"
        print(f"Open http://127.0.0.1:{args.web_port}/dashboard-preview.html when Spring Boot is ready.", flush=True)
        command = [str(GRADLE), "--offline", "bootRun"] if args.offline else [str(GRADLE), "bootRun"]
        server = subprocess.Popen(command, cwd=ROOT / "server", env=environment)
        return server.wait()
    finally:
        stop(server)
        stop(card_model)
        stop(model)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
