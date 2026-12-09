"""Run the Java API with PostgreSQL, fake HTTP providers and no FastAPI upstream."""

import json
import os
import socket
import subprocess
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Event, Thread
from time import monotonic, sleep

import httpx
import pytest

from claimtrace.db.session import engine

JAR = os.getenv("CLAIMTRACE_SPRING_JAR")
pytestmark = pytest.mark.skipif(
    not JAR or not os.getenv("TEST_DATABASE_URL") or engine.dialect.name != "postgresql",
    reason="Build the Spring jar and select a disposable PostgreSQL database to test the Java pipeline.",
)

CLAIM = "The line opened on 6 November 2021."
QUOTE = "The line opened to passengers on 6 November 2021."
SOURCE = f"# Opening\n\n{QUOTE}\n\nA saved operator report."


class ProviderHandler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if self.path == "/search":
            self.server.calls["search"] += 1
            if "stop fixture" in body["query"]:
                self.server.searching.set()
                self.server.release.wait(10)
            result = {"results": [{"url": "https://bbc.com/transport", "title": "Transport report", "raw_content": SOURCE}]}
        elif self.path == "/extract":
            self.server.calls["extract_url"] += 1
            result = {"results": [{"url": body["urls"][0], "raw_content": SOURCE}]}
        elif self.path == "/chat/completions":
            result = self.answer(body)
        else:
            self.send_error(404)
            return
        encoded = json.dumps(result).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(encoded)))
        self.end_headers()
        self.wfile.write(encoded)

    def answer(self, body):
        system, user = (message["content"] for message in body["messages"])
        if "# Task: split text into claims" in system:
            self.server.calls["extraction"] += 1
            marker = next((word for word in ("invented fixture", "review fixture", "stop fixture") if word in user), "")
            content = {"claims": [{"text": f"{CLAIM} {marker}".strip(), "search_query": marker or "line opened",
                                   "checkworthiness": 0.9, "topic": "transport", "text_vi": "Tuyến mở cửa."}]}
        elif "# Task: judge one claim" in system:
            self.server.calls["judge"] += 1
            content = {
                "verdict": "supported", "confidence": 0.8, "review": "The report gives the date.",
                "citations": [{"evidence_id": "E1", "relation": "supporting", "freshness": "current",
                               "quote": "Words absent from every source." if "invented fixture" in user else QUOTE}],
            }
        else:
            self.server.calls["review"] += 1
            content = {"questions": [{"claim": 1, "question": "Which line?", "options": ["The city line"]}]
                       if "review fixture" in user else []}
        return {"model": body["model"], "choices": [{"message": {"content": json.dumps(content)}}]}


@pytest.fixture
def java(client, tmp_path):
    jar = Path(JAR).resolve(strict=True)
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        spring_port = sock.getsockname()[1]
    with ThreadingHTTPServer(("127.0.0.1", 0), ProviderHandler) as fake:
        fake.calls = Counter()
        fake.searching = Event()
        fake.release = Event()
        worker = Thread(target=fake.serve_forever, daemon=True)
        worker.start()
        provider_url = f"http://127.0.0.1:{fake.server_port}"
        database = engine.url
        env = dict(os.environ, SERVER_PORT=str(spring_port),
                   SPRING_DATASOURCE_URL=f"jdbc:postgresql://{database.host}:{database.port or 5432}/{database.database}",
                   SPRING_DATASOURCE_USERNAME=database.username, SPRING_DATASOURCE_PASSWORD=database.password or "",
                   CLAIMTRACE_FASTAPI_URL="http://127.0.0.1:1", OPENROUTER_API_KEY="fixture", TAVILY_API_KEY="fixture",
                   CLAIMTRACE_OPENROUTER_URL=provider_url, CLAIMTRACE_TAVILY_URL=provider_url)
        java_bin = (Path(os.environ["JAVA_HOME"]) / "bin/java") if os.getenv("JAVA_HOME") else "java"
        log = tmp_path / "spring.log"
        with log.open("w") as stdout, subprocess.Popen([java_bin, "-jar", jar], env=env, stdout=stdout,
                                                       stderr=subprocess.STDOUT) as process:
            try:
                with httpx.Client(base_url=f"http://127.0.0.1:{spring_port}", cookies=dict(client.cookies), timeout=3) as browser:
                    until = monotonic() + 20
                    while monotonic() < until and process.poll() is None:
                        try:
                            if browser.get("/api/health").json() == {"ok": True, "canRunChecks": True}:
                                break
                        except httpx.TransportError:
                            sleep(0.1)
                    else:
                        pytest.fail(log.read_text())
                    yield browser, fake
            finally:
                fake.release.set()
                process.terminate()
                try:
                    process.wait(timeout=8)
                except subprocess.TimeoutExpired:
                    process.kill()
                fake.shutdown()


def start(browser, **body):
    response = browser.post("/api/check", json=body)
    assert response.status_code == 202, response.text
    assert response.json()["status"] == "queued"
    return f"/api/check/{response.json()['id']}"


def wait_for(browser, path, *statuses):
    until = monotonic() + 10
    while monotonic() < until:
        response = browser.get(path)
        assert response.status_code == 200, response.text
        check = response.json()
        if check["status"] in (*statuses, "failed"):
            assert check["status"] in statuses, check
            return check
        sleep(0.08)
    pytest.fail(f"{path} did not reach {statuses}. Last response: {check}")


def test_java_creates_and_assesses_checks_with_no_fastapi_upstream(java):
    browser, fake = java
    assert browser.get("/api/auth/me").status_code == 502
    path = start(browser, inputType="text", text=CLAIM)
    check = wait_for(browser, path, "completed")
    [claim] = check["claims"]
    verdict = claim["current"]
    assert claim["text"] == CLAIM
    assert verdict["verdict"] == "supported"
    assert [judge["primary"] for judge in verdict["judges"]] == [True, False]
    assert fake.calls["judge"] == 2
    assert [citation["quote"] for judge in verdict["judges"] for citation in judge["citations"]] == [QUOTE, QUOTE]
    evidence = browser.get(f"/api/claims/{claim['id']}/evidence").json()
    assert [(row["id"], row["excerpt"]) for row in evidence] == [(verdict["citedEvidenceIds"][0], QUOTE)]

    invalid = start(browser, inputType="text", text=f"{CLAIM} invented fixture")
    [claim] = wait_for(browser, invalid, "completed")["claims"]
    assert claim["status"] == "unavailable"
    assert claim["current"] is None
    assert fake.calls["judge"] == 6

    review = start(browser, inputType="text", text=f"{CLAIM} review fixture")
    awaiting = wait_for(browser, review, "awaiting_input")
    assert awaiting["review"]["questions"][0]["question"] == "Which line?"
    assert browser.post(f"{review}/review", json={"answers": [{"claim": 1, "answer": "The city line"}]}).status_code == 202
    assert wait_for(browser, review, "completed")["claimCount"] == 1

    url = start(browser, inputType="url", url="https://example.org/story")
    assert wait_for(browser, url, "completed")["article"]["publisher"] == "example.org"
    assert fake.calls["extract_url"] == 1

    file = start(browser, inputType="text", files=[{"name": "input.txt", "text": CLAIM, "size": len(CLAIM)}])
    assert wait_for(browser, file, "completed")["title"] == "input.txt"

    stopped = start(browser, inputType="text", text=f"{CLAIM} stop fixture")
    assert fake.searching.wait(5)
    assert browser.post(f"{stopped}/stop").status_code == 202
    fake.release.set()
    halted = wait_for(browser, stopped, "stopped")
    assert halted["claims"] == []
    assert not any(task["status"] == "running" for task in halted["progress"])
