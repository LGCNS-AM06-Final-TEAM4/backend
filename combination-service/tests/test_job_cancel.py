from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from uuid import uuid4

import pytest
from sqlalchemy import Column, MetaData, String, Table, create_engine, select, update
from sqlalchemy.orm import sessionmaker

from app.services.card_jobs import Job, Snapshot
from app.services.job_completion import publish_if_running

URL = "/api/v1/ai-shopping/jobs/"


class SqlJobs:
    """Test-only mapping to exercise the transaction contract with independent sessions."""

    def __init__(self, engine):
        meta = MetaData()
        self.jobs = Table(
            "jobs",
            meta,
            Column("id", String, primary_key=True),
            Column("owner", String),
            Column("status", String),
        )
        self.outputs = Table("outputs", meta, Column("value", String))
        meta.create_all(engine)
        self.id = uuid4()
        self.kind = "COMBINATION"
        with engine.begin() as conn:
            conn.execute(
                self.jobs.insert().values(id=str(self.id), owner="user-a", status="RUNNING")
            )

    def read(self, db, job_id):
        row = db.execute(select(self.jobs).where(self.jobs.c.id == str(job_id))).first()
        if row:
            return Job(job_id, Snapshot(row.owner, "r", 2, {}, "", "COOK"), row.status, self.kind)

    def transition(self, db, job_id, owner, status):
        cols = self.jobs.c
        return (
            db.execute(
                update(self.jobs)
                .where(cols.id == str(job_id), cols.owner == owner, cols.status == "RUNNING")
                .values(status=status)
            ).rowcount
            == 1
        )

    def save(self, db):
        db.execute(self.outputs.insert(), [{"value": "result"}, {"value": "EVT-005"}])


@pytest.fixture
def setup(shopping, tmp_path):
    from app.core.database import get_db

    client, _ = shopping
    engine = create_engine(f"sqlite:///{tmp_path / 'race.db'}")
    sessions = sessionmaker(engine)
    store = client.app.state.shopping_jobs = SqlJobs(engine)

    def session():
        with sessions() as db:
            yield db

    client.app.dependency_overrides[get_db] = session
    yield client, sessions, store
    engine.dispose()


@pytest.mark.parametrize("kind", ["EVENT_CARDS", "COMBINATION"])
def test_cancel(setup, kind):
    c, sessions, store = setup
    store.kind = kind
    url = URL + str(store.id)
    missing = c.delete(URL + str(uuid4()))
    foreign = c.delete(url, headers={"X-User-Id": "other"})
    assert missing.status_code == foreign.status_code == 404
    assert (
        foreign.json()["error"]
        == missing.json()["error"]
        == {"code": "JOB_NOT_FOUND", "message": "작업을 찾을 수 없습니다."}
    )
    response = c.delete(url)
    assert response.status_code == 204 and response.content == b""
    retry = c.delete(url)
    assert retry.status_code == 409
    assert retry.json()["error"] == {
        "code": "JOB_ALREADY_FINISHED",
        "message": "이미 종료된 작업입니다.",
    }
    with sessions.begin() as db:
        assert not publish_if_running(db, store, store.id, "user-a", store.save)
        assert store.read(db, store.id).status == "CANCELED"
        assert not db.execute(select(store.outputs)).all()


def test_finished(setup):
    c, sessions, store = setup
    with sessions.begin() as db:
        assert publish_if_running(db, store, store.id, "user-a", store.save)
    assert c.delete(URL + str(store.id)).status_code == 409


def test_abort_publication(setup):
    c, sessions, store = setup

    def broken(db):
        store.save(db)
        raise ValueError("outbox")

    with pytest.raises(ValueError, match="outbox"), sessions.begin() as db:
        publish_if_running(db, store, store.id, "user-a", broken)
    assert c.delete(URL + str(store.id)).status_code == 204
    with sessions() as db:
        assert not db.execute(select(store.outputs)).all()


def test_race(setup, monkeypatch):
    c, sessions, store = setup
    barrier = Barrier(2, timeout=5)
    transition = store.transition

    def together(*args):
        barrier.wait()
        return transition(*args)

    monkeypatch.setattr(store, "transition", together)
    with ThreadPoolExecutor(max_workers=1) as pool:
        attempt = pool.submit(c.delete, URL + str(store.id))
        with sessions.begin() as db:
            won = publish_if_running(db, store, store.id, "user-a", store.save)
        assert attempt.result().status_code == (409 if won else 204)
    with sessions() as db:
        assert store.read(db, store.id).status == ("SUCCEEDED" if won else "CANCELED")
        assert len(db.execute(select(store.outputs)).all()) == (2 if won else 0)
