"""Run Spring Boot with PostgreSQL and fake HTTP providers."""

import json
import os
import socket
import subprocess
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Barrier, Event, Thread
from time import monotonic, sleep
from uuid import uuid4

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
SOURCE = f"# Opening\n\n{QUOTE}\n\nA saved operator report. Riders in 2026: Alpha 60%, Beta 40%. Alpha 60 trips; Beta 40 trips."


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
        system, user = (message["content"] for message in body["messages"][:2])
        if "# Task: split text into claims" in system:
            self.server.calls["extraction"] += 1
            marker = next((word for word in ("invented fixture", "review fixture", "stop fixture") if word in user), "")
            chart = "chart fixture" in user
            text = CLAIM if not chart else "The line opened in Hà Nội on 6 November 2021."
            content = {"claims": [{"text": f"{text} {marker}".strip(), "search_query": marker or "line opened",
                                   "checkworthiness": 0.9, "topic": "transport", "text_vi": "Tuyến mở cửa.",
                                   "pie_chart": chart, "bar_chart": chart,
                                   "map_places": [{"name": "Hà Nội", "country": "VN"}] if chart else []}]}
        elif "# Read a comparable set of figures from one source" in system:
            content = {"comparison": {"title": "Trips", "unit": "trips", "unit_quote": "Alpha 60 trips",
                                      "evidence_id": "E1", "decimal_separator": ".", "points": [
                                          {"name": "Alpha", "figure": "60", "quote": "Alpha 60 trips"},
                                          {"name": "Beta", "figure": "40", "quote": "Beta 40 trips"},
                                      ]}}
        elif "# Read a distribution from one source" in system:
            content = {"breakdown": {"title": "Riders", "unit": "percent", "evidence_id": "E1", "parts": [
                {"name": "Alpha", "figure": "60%", "quote": "Alpha 60%"},
                {"name": "Beta", "figure": "40%", "quote": "Beta 40%"},
            ]}}
        elif "# Task: find the sources for one claim" in system:
            content = {"urls": ["https://bbc.com/transport"]}
        elif "# Task: judge one claim" in system:
            self.server.calls["judge"] += 1
            content = {
                "verdict": "supported", "confidence": 0.8, "review": "The report gives the date.",
                "citations": [{"evidence_id": "E1", "relation": "supporting", "freshness": "current",
                               "quote": "Words absent from every source." if "invented fixture" in user else QUOTE}],
            }
        elif "# Task: answer a question about a finished check" in system:
            if "wait before answer fixture" in user:
                self.server.chat_in_flight.set()
                self.server.chat_release.wait(10)
            if "search fixture" in user and not any(message["role"] == "tool" for message in body["messages"]):
                return {"model": body["model"], "choices": [{"message": {"role": "assistant", "content": None, "tool_calls": [
                    {"id": "lookup1", "type": "function", "function": {"name": "search_web", "arguments": '{"query":"opening date"}'}}
                ]}}]}
            content = {"answer": "The saved report confirms the date.",
                       "source_urls": ["https://bbc.com/transport", "https://invented.example/fake"]}
        else:
            self.server.calls["review"] += 1
            content = {"questions": [{"claim": 1, "question": "Which line?", "options": ["The city line"]}]
                       if "review fixture" in user else []}
        return {"model": body["model"], "choices": [{"message": {"content": json.dumps(content)}}]}


@contextmanager
def spring_server(tmp_path):
    jar = Path(JAR).resolve(strict=True)
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        spring_port = sock.getsockname()[1]
    with ThreadingHTTPServer(("127.0.0.1", 0), ProviderHandler) as fake:
        fake.calls = Counter()
        fake.searching = Event()
        fake.release = Event()
        fake.chat_in_flight = Event()
        fake.chat_release = Event()
        worker = Thread(target=fake.serve_forever, daemon=True)
        worker.start()
        provider_url = f"http://127.0.0.1:{fake.server_port}"
        database = engine.url
        env = dict(os.environ, SERVER_PORT=str(spring_port),
                   SPRING_DATASOURCE_URL=f"jdbc:postgresql://{database.host}:{database.port or 5432}/{database.database}",
                   SPRING_DATASOURCE_USERNAME=database.username, SPRING_DATASOURCE_PASSWORD=database.password or "",
                   OPENROUTER_API_KEY="fixture", TAVILY_API_KEY="fixture",
                   CLAIMTRACE_OPENROUTER_URL=provider_url, CLAIMTRACE_TAVILY_URL=provider_url)
        java_bin = (Path(os.environ["JAVA_HOME"]) / "bin/java") if os.getenv("JAVA_HOME") else "java"
        log = tmp_path / "spring.log"
        with log.open("w") as stdout, subprocess.Popen([java_bin, "-jar", jar], env=env, stdout=stdout,
                                                       stderr=subprocess.STDOUT) as process:
            try:
                with httpx.Client(base_url=f"http://127.0.0.1:{spring_port}", timeout=4) as browser:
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
                fake.chat_release.set()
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


@pytest.fixture
def java(tmp_path):
    with spring_server(tmp_path) as server:
        yield server


def register(browser):
    name = "reader_" + uuid4().hex[:12]
    password = "correct horse battery"
    response = browser.post("/api/auth/register", json={"username": name, "password": password, "passwordConfirmation": password})
    assert response.status_code == 201, response.text
    assert "httponly" in response.headers["set-cookie"].lower()
    return name, password


def test_java_creates_and_assesses_checks(java):
    browser, fake = java
    assert browser.get("/api/auth/me").status_code == 401
    assert browser.get("/api/unmapped-probe").status_code == 404
    register(browser)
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

    same = start(browser, inputType="url", url="https://www.bbc.com/transport?utm_source=fixture")
    [claim] = wait_for(browser, same, "completed")["claims"]
    assert claim["current"]["verdict"] == "insufficient_evidence"
    assert claim["evidenceIds"] == []

    file = start(browser, inputType="text", files=[{"name": "input.txt", "text": CLAIM, "size": len(CLAIM)}])
    assert wait_for(browser, file, "completed")["title"] == "input.txt"

    charts = start(browser, inputType="text", text=f"{CLAIM} chart fixture")
    [chart_claim] = wait_for(browser, charts, "completed")["claims"]
    assert chart_claim["locationMap"]["places"][0]["named"] == "Hà Nội"
    assert [part["value"] for part in chart_claim["pieChart"]["parts"]] == [60, 40]
    assert [point["value"] for point in chart_claim["barChart"]["points"]] == [60, 40]

    stopped = start(browser, inputType="text", text=f"{CLAIM} stop fixture")
    assert fake.searching.wait(5)
    assert browser.post(f"{stopped}/stop").status_code == 202
    fake.release.set()
    halted = wait_for(browser, stopped, "stopped")
    assert halted["claims"] == []
    assert not any(task["status"] == "running" for task in halted["progress"])

def test_java_account_chat_and_concurrent_corrections(java):
    browser, fake = java
    username, password = register(browser)
    signed_in = browser.get("/api/auth/me")
    assert signed_in.status_code == 200 and signed_in.json()["username"] == username
    account_id = signed_in.json()["id"]
    settings = browser.patch("/api/auth/me", json={
        "preferredSourceLanguage": "vi",
        "searchOptions": {"sourcesPerClaim": 2, "blockedDomains": ["https://www.example.org/section"]},
    })
    assert settings.status_code == 200, settings.text
    assert settings.json()["searchOptions"]["blockedDomains"] == ["example.org"]
    assert browser.patch("/api/auth/me", json={
        "apiProvider": {"baseUrl": "https://127.0.0.1/v1", "model": "shared", "judgeModels": ["a", "b"]},
        "apiKey": "fixture-token",
    }).status_code == 422
    assert browser.post("/api/auth/logout").status_code == 204
    assert browser.post("/api/auth/login", json={"username": username, "password": password}).json()["id"] == account_id
    old_cookie = dict(browser.cookies)
    new_password = "a different long password"
    changed = browser.post("/api/auth/me/password", json={
        "currentPassword": password, "newPassword": new_password, "passwordConfirmation": new_password,
    })
    assert changed.status_code == 200, changed.text
    with httpx.Client(base_url=browser.base_url, cookies=old_cookie, timeout=5) as expired:
        assert expired.get("/api/auth/me").status_code == 401

    path = start(browser, inputType="text", text=CLAIM)
    completed = wait_for(browser, path, "completed")
    [claim] = completed["claims"]
    edits = f"/api/claims/{claim['id']}/corrections"
    barrier = Barrier(2)
    cookie = dict(browser.cookies)

    def edit():
        with httpx.Client(base_url=browser.base_url, cookies=cookie, timeout=8) as client:
            barrier.wait(timeout=5)
            return client.post(edits, json={
                "expectedVersion": 1, "verdict": "outdated", "reason": "The original date has been corrected.",
                "evidenceIds": claim["evidenceIds"],
            })

    with ThreadPoolExecutor(2) as executor:
        a, b = executor.submit(edit), executor.submit(edit)
        results = sorted([a.result(), b.result()], key=lambda result: result.status_code)
    assert [result.status_code for result in results] == [201, 409], [result.text for result in results]
    assert results[1].json()["detail"] == {"expectedVersion": 1, "currentVersion": 2}
    assert results[0].json()["revision"]["version"] == 2
    revisions = browser.get(f"/api/claims/{claim['id']}/revisions").json()
    assert [revision["version"] for revision in revisions] == [1, 2]

    followup = browser.post(f"{path}/messages", json={"question": "search fixture"})
    assert followup.status_code == 201, followup.text
    assert [source["url"] for source in followup.json()["sources"]] == ["https://bbc.com/transport"]
    assert browser.get(path).json()["messages"][0]["id"] == followup.json()["id"]

    def ask_during_clear():
        with httpx.Client(base_url=browser.base_url, cookies=cookie, timeout=12) as client:
            return client.post(f"{path}/messages", json={"question": "wait before answer fixture"})

    with ThreadPoolExecutor(1) as executor:
        pending = executor.submit(ask_during_clear)
        assert fake.chat_in_flight.wait(5)
        assert browser.delete(f"{path}/messages").status_code == 204
        fake.chat_release.set()
        assert pending.result().status_code == 409
    assert browser.get(path).json()["messages"] == []

    earlier = browser.post("/api/checks/similar", json={"text": CLAIM}).json()
    assert earlier["claims"][0]["verdict"] == "outdated"
    assert browser.post(f"{path}/feedback", json={"helpful": True}).status_code == 201
    with httpx.Client(base_url=browser.base_url, timeout=3) as outsider:
        register(outsider)
        assert outsider.post(edits, json={"expectedVersion": 2}).status_code == 404
        assert outsider.get(path).status_code == 404
    assert browser.delete(path).status_code == 200
    assert browser.get(path).status_code == 404
