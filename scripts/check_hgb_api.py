"""Verify the public HGB, the Kotlin API and a disposable H2 database together."""
import math
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from http.server import ThreadingHTTPServer
from threading import Thread
from time import monotonic, sleep

from serve_model import Handler
from smoke_contextual_api import http_json

ROOT = Path(__file__).resolve().parents[1]
EVENTS = "/api/bank/contextual-events"
DECISIONS = "/api/bank/contextual-decisions?limit=100"


def require(condition, message):
    if not condition:
        raise AssertionError(message)


class CheckHandler(Handler):
    """Change only the outgoing evidence after the real model has scored the event."""

    def send_json(self, status, body):
        if self.path == "/score/bank/contextual" and status == 200:
            self.server.calls += 1
            if self.server.change_count:
                value = body["featureSnapshot"]["sender_90d_count_log"]
                require(math.isclose(value, math.log1p(4)), "unexpected 90-day feature")
                require(body["observedContext"]["sender90dCount"] == 4, "unexpected display value")
                body["featureSnapshot"]["sender_90d_count_log"] = math.log1p(5)
                self.server.changed += 1
        super().send_json(status, body)


def check_retry(base, model):
    def transfer(day, amount):
        return {
            "출금계좌일련번호": "ci-sender", "입금계좌일련번호": "ci-recipient",
            "출금금융회사일련번호": "10", "입금금융회사일련번호": "20",
            "자금구분": "0", "거래금액": amount, "거래시간대": 9, "매체구분": "2", "거래일자": day,
        }

    def count():
        status, page, _ = http_json(base, DECISIONS)
        require(status == 200, "cannot read decisions")
        return page["totalCount"]

    before = count()
    # April 1: Jan 1 is 91 days ago, Jan 2 is included, today is excluded.
    for idx, day in enumerate(("20240101", "20240102", "20240302", "20240325", "20240331", "20240401")):
        status, _, _ = http_json(base, EVENTS, transfer(day, 5000 + idx * 1000), f"seed-{idx}")
        require(status == 201, f"seed {idx}: {status}")
    baseline = before + 6
    require(count() == baseline, "incorrect starting count")
    payload = transfer("20240401", 30000)
    calls = model.calls
    model.change_count = True
    status, _, _ = http_json(base, EVENTS, payload, "retry")
    require(status == 502 and model.changed == 1 and count() == baseline, "invalid response persisted")
    model.change_count = False
    status, created, raw = http_json(base, EVENTS, payload, "retry")
    require(status == 201 and count() == baseline + 1, "correction not saved once")
    require(created["observedContext"]["sender90dCount"] == 4, "incorrect saved history")
    status, _, replay = http_json(base, EVENTS, payload, "retry")
    require(status == 200 and replay == raw and count() == baseline + 1, "replay changed decision")
    require(model.calls == calls + 2, "unexpected inference count")
    print("PASS: HTTP 502/201/200, new decisions 0/1/1 (cumulative), HGB calls 2")


def wait_for_api(process, log):
    deadline = monotonic() + 90
    while monotonic() < deadline:
        output = log.read_text(encoding="utf-8", errors="replace")
        match = re.search(r"Tomcat started on port (\d+)", output)
        if match and "Started OddmarkApplication" in output:
            return "http://127.0.0.1:" + match[1]
        if process.poll() is not None:
            break
        sleep(0.25)
    raise RuntimeError("API startup failed: " + output[-2000:])


def main():
    with ThreadingHTTPServer(("127.0.0.1", 0), CheckHandler) as model, tempfile.TemporaryDirectory() as temp:
        model.calls = model.changed = 0
        model.change_count = False
        Thread(target=model.serve_forever, daemon=True).start()
        url = f"http://127.0.0.1:{model.server_port}"
        log = Path(temp) / "api.log"
        env = {key: os.environ[key] for key in ("PATH", "JAVA_HOME", "SYSTEMROOT", "TEMP", "TMP", "HOME")
               if key in os.environ}
        with log.open("wb") as stream, subprocess.Popen([
            "java", "-jar", "build/libs/oddmark-server-0.1.0.jar",
            "--server.port=0", "--server.address=127.0.0.1", "--fraud.model-url=" + url,
            "--spring.datasource.url=jdbc:h2:mem:oddmark_ci;DB_CLOSE_DELAY=-1",
        ], cwd=ROOT / "server", env=env, stdout=stream, stderr=subprocess.STDOUT) as api:
            try:
                base = wait_for_api(api, log)
                subprocess.run([sys.executable, str(ROOT / "scripts/smoke_contextual_api.py"),
                                "--base-url", base, "--model-url", url], check=True, timeout=120)
                check_retry(base, model)
            finally:
                api.terminate()
                try:
                    api.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    api.kill()
                model.shutdown()


if __name__ == "__main__":
    main()
