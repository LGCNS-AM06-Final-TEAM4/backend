"""Real PostgreSQL tests: isolated schema per test, production DDL, concurrent sessions."""

import asyncio
import os
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from threading import Barrier
from uuid import uuid4

import pytest
from sqlalchemy import create_engine, event, text
from sqlalchemy.orm import sessionmaker

from app.models.combination import Combination
from app.models.generation_job import DraftOutbox
from app.services.job_repository import JobRepository
from app.services.job_worker import draft_payload, run_one
from tests.test_generation_jobs import accept_sample, counts, provider


@pytest.fixture
def pg_repo():
    url = os.environ.get("GENERATION_TEST_DATABASE_URL")
    if not url:
        if os.environ.get("GENERATION_REQUIRE_POSTGRES") == "1":
            pytest.fail("GENERATION_TEST_DATABASE_URL is required in the PostgreSQL CI job")
        pytest.skip("isolated PostgreSQL integration DB not configured")
    schema = "generation_test_" + uuid4().hex
    admin = create_engine(url)
    if admin.dialect.name != "postgresql":
        pytest.fail("PostgreSQL required; SQLite cannot validate locking")
    with admin.begin() as db:
        db.execute(text(f"CREATE SCHEMA {schema}"))
    engine = create_engine(url, connect_args={"options": f"-csearch_path={schema}"})
    migration_names = [
        "004_combination_detail.sql",
        "005_combination_generation_command.sql",
        "006_combination_outbox.sql",
        "007_generation_jobs.sql",
    ]
    statements = []
    for name in migration_names:
        ddl = (Path(__file__).parents[1] / "migrations" / name).read_text(encoding="utf-8")
        ddl = ddl.replace("combination.", f"{schema}.")
        ddl = "\n".join(line for line in ddl.splitlines() if not line.lstrip().startswith("--"))
        statements.extend(ddl.split(";"))
    try:
        with engine.begin() as db:
            for statement in statements:
                if statement.strip():
                    db.exec_driver_sql(statement)
        yield JobRepository(sessionmaker(bind=engine, expire_on_commit=False), clock=lambda: 1000)
    finally:
        engine.dispose()
        with admin.begin() as db:
            db.execute(text(f"DROP SCHEMA {schema} CASCADE"))
        admin.dispose()


def test_concurrent_accept_creates_one_job(pg_repo):
    key = str(uuid4())
    barrier = Barrier(8)

    def accept(_):
        barrier.wait()
        return accept_sample(pg_repo, key)["jobId"]

    with ThreadPoolExecutor(max_workers=8) as pool:
        job_ids = list(pool.map(accept, range(8)))
    assert len(set(job_ids)) == 1
    assert counts(pg_repo) == (1, 0, 0)


def test_concurrent_workers_save_one_result_and_event(pg_repo):
    job = accept_sample(pg_repo)
    barrier = Barrier(6)

    def execute(_):
        barrier.wait()
        return asyncio.run(run_one(pg_repo, provider()))

    with ThreadPoolExecutor(max_workers=6) as pool:
        results = list(pool.map(execute, range(6)))
    assert sum(results) == 1
    assert pg_repo.status("test-user", job["jobId"])["status"] == "SUCCEEDED"
    with pg_repo.sessions() as db:
        assert db.get(Combination, pg_repo.status("test-user", job["jobId"])["resultId"]) is not None
    assert counts(pg_repo) == (1, 1, 1)


def test_stale_worker_cannot_commit_after_reclaim(pg_repo):
    accept_sample(pg_repo)
    first = pg_repo.claim()
    pg_repo.clock = lambda: 1061
    second = pg_repo.claim()
    from app.services.combination_calculator import calculate_combination
    from app.services.combination_models import parse_calculation_input

    calculation = parse_calculation_input(second.snapshot["calculationInput"])
    result = asyncio.run(calculate_combination(calculation, provider()))
    assert not pg_repo.complete(first, result, draft_payload(first, result))
    assert pg_repo.complete(second, result, draft_payload(second, result))
    assert not pg_repo.complete(second, result, draft_payload(second, result))
    assert counts(pg_repo) == (1, 1, 1)


def test_outbox_insert_failure_is_atomic_on_postgres(pg_repo):
    job = accept_sample(pg_repo)

    def fail(*args):
        raise RuntimeError("outbox storage failure")

    event.listen(DraftOutbox, "before_insert", fail)
    try:
        asyncio.run(run_one(pg_repo, provider()))
    finally:
        event.remove(DraftOutbox, "before_insert", fail)
    assert pg_repo.status("test-user", job["jobId"])["status"] == "FAILED"
    assert counts(pg_repo) == (1, 0, 0)
