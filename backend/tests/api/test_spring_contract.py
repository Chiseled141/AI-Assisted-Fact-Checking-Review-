"""Compare Spring responses with the saved Python contract on a disposable PostgreSQL database."""

import os
from datetime import UTC, datetime, timedelta

import pytest
from sqlalchemy import select, text

from claimtrace.db.models import Check, CheckMessage, Evidence, UserSession
from claimtrace.db.session import SessionLocal, engine
from tests.api.test_spring_pipeline import JAR, spring_server
from tests.conftest import PASSWORD
from tests.helpers import run

pytestmark = pytest.mark.skipif(
    not JAR or not os.getenv("TEST_DATABASE_URL") or engine.dialect.name != "postgresql",
    reason="Build the Spring jar and select a disposable PostgreSQL database to test the API contract.",
)


@pytest.fixture
def adopted_java(client, tmp_path):
    # The Python fixture has rebuilt its legacy schema. Have Flyway adopt that schema for this test.
    with engine.begin() as connection:
        connection.execute(text("DROP TABLE IF EXISTS flyway_schema_history"))
        connection.execute(text("ALTER TABLE checks DROP COLUMN runner, DROP COLUMN worker_started_at"))
    with spring_server(tmp_path) as (browser, _):
        yield browser


def assert_match(browser, fastapi, path):
    expected = fastapi.get(path)
    actual = browser.get(path)
    assert actual.status_code == expected.status_code, (path, actual.text)
    assert actual.json() == expected.json(), path


def test_read_contract_and_native_writes(client, adopted_java):
    check = run(client)
    check_id = check["id"]
    claim_id = check["claims"][0]["id"]
    check_path = f"/api/check/{check_id}"
    claim_path = f"/api/claims/{claim_id}"
    with SessionLocal.begin() as session:
        stored = session.get(Check, check_id)
        stored.review = {
            "claims": [{"position": 1, "text": "A saved claim"}],
            "choose": False,
            "questions": [],
            "answer": {"claim": 1},
            "extraction": {"internal": "Never returned"},
        }
        session.add_all([
            CheckMessage(
                check_id=check_id, question="Why?", answer="From  the saved source.",
                model="anthropic/claude-haiku-5.5",
            ),
            CheckMessage(
                check_id=check_id, question="How?", answer="Here is a second answer.",
                reference={"kind": "message", "title": "Why?"},
            ),
        ])
        session.add(Check(user_id=client.user_id, title="In progress", input_type="text", judge_ids=[]))
        session.add(Check(user_id=client.user_id, title="No claims", input_type="text", judge_ids=[], status="completed",
                          progress=[{"id": "old", "task": "extraction", "status": "completed",
                                     "startedAt": "2026-01-01T00:00:00+00:00", "inputCategory": "no_factual_claim"}]))

    reads = (
        "/api/checks", "/api/checks?query=passengers", "/api/checks?status=processing",
        "/api/checks?status=failed", "/api/checks?status=completed&page=2&pageSize=1",
        "/api/checks?page=30", "/api/checks?page=0", "/api/checks?pageSize=101", "/api/checks?page=nan",
        check_path, f"{claim_path}/revisions", "/api/stats", f"{claim_path}/evidence",
    )
    browser = adopted_java
    assert browser.get(check_path).status_code == 401
    signed_in = browser.post("/api/auth/login", json={"username": "tester", "password": PASSWORD})
    assert signed_in.status_code == 200, signed_in.text
    assert "httponly" in signed_in.headers["set-cookie"].lower()
    assert browser.get("/api/auth/me").json() == signed_in.json()

    for path in reads:
        assert_match(browser, client, path)
    assert browser.get(check_path).json()["claims"][0]["currentVersion"] == 1
    assert "extraction" not in browser.get(check_path).json()["review"]

    correction = browser.post(f"{claim_path}/corrections", json={
        "verdict": "outdated", "reason": "A later timetable replaced these dates.",
        "evidenceIds": [], "expectedVersion": 1,
    })
    assert correction.status_code == 201, correction.text
    assert browser.get(check_path).json()["claims"][0]["currentVersion"] == 2
    assert_match(browser, client, f"{claim_path}/revisions")
    assert_match(browser, client, check_path)
    assert browser.post(f"{claim_path}/corrections", json={
        "verdict": "outdated", "reason": "A later timetable replaced these dates.",
        "evidenceIds": [], "expectedVersion": 1,
    }).json() == {"detail": {"expectedVersion": 1, "currentVersion": 2}}

    assert browser.post("/api/auth/logout").status_code == 204
    assert browser.get("/api/checks").status_code == 401
    assert browser.post("/api/auth/register", json={
        "username": "second-user", "password": PASSWORD, "passwordConfirmation": PASSWORD,
    }).status_code == 201
    assert browser.get("/api/checks").json()["items"] == []
    assert browser.get(check_path).status_code == 404
    assert browser.get(f"{claim_path}/revisions").status_code == 404
    assert browser.get("/api/stats").json() == {"checks": 0, "labelDistribution": {}, "averageSeconds": None}

    with SessionLocal.begin() as session:
        for signed_in in session.scalars(select(UserSession).where(UserSession.user_id == client.user_id)):
            signed_in.expires_at = datetime.now(UTC) - timedelta(seconds=1)
    browser.cookies.clear()
    browser.cookies.update(dict(client.cookies))
    assert browser.get("/api/checks").status_code == 401


def test_saved_evidence_formatting(client, adopted_java):
    check = run(client)
    claim = check["claims"][0]
    path = f"/api/claims/{claim['id']}/evidence"
    browser = adopted_java
    browser.cookies.update(dict(client.cookies))
    rows = [f"| {index} | Film {index} | ${1000 - index} |" for index in range(1, 13)]
    table = "\n".join(["| Rank | Film | Sales |", "|---|---|---|", *rows])
    legacy_excerpt = "[![Photo 84: Opening ceremony](https://example.org/photo)](https://example.org)"
    unrelated = "Community sports results for each city. " * 24
    cases = [
        (f"{rows[10]} {rows[11]}", table),
        ("Inflation 1.8 3.2 3.3", "2021 2022 2023\nInflation 1.8 3.2 3.3"),
        (legacy_excerpt, f"{unrelated}\n{claim['text']}\n{unrelated}"),
        ("&ldquo;Doanh thu tăng&rdquo; &amp; ổn định", "Nguồn chính thức"),
        ("A saved exact quote with translation.", "A saved exact quote with translation."),
        ("Select automatic updates", "Navigation\nCoinbase Bitcoin\nObservations\n2026-11-01: 78,110.97\n"
         "Fullscreen\nPermalink/Embed"),
    ]
    for excerpt, page in cases:
        with SessionLocal.begin() as session:
            evidence = session.get(Evidence, claim["evidenceIds"][0])
            evidence.excerpt = excerpt
            evidence.source.text = page
            evidence.translations = {"vi": "Bản dịch đã lưu."}
        assert_match(browser, client, path)
