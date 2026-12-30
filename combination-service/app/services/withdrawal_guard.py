"""Per-user reader-writer withdrawal lock and tombstone lookup guards.

Normal HTTP and worker writes acquire a **shared** lock for ``user_id`` so
concurrent requests by the same active user run in parallel without contention.
EVT-001 withdrawal processing acquires an **exclusive** lock for ``user_id`` so
in-flight writes either finish before cleanup deletes their rows or wait until
the tombstone is committed and abort with 401 / discard without recreating data.
"""

from __future__ import annotations

import hashlib
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from threading import Condition, Lock, get_ident

from sqlalchemy import select, text
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session

from app.api.common import Problem
from app.models.withdrawn_user import WithdrawnUser


class _RWLock:
    """Writer-preferring reentrant reader-writer lock for SQLite test serialization."""

    def __init__(self) -> None:
        self._cond = Condition(Lock())
        self._readers_by_thread: dict[int, int] = {}
        self._writer_thread: int | None = None
        self._writer_depth = 0
        self._waiting_writers = 0

    def acquire_shared(self) -> None:
        tid = get_ident()
        with self._cond:
            if self._writer_thread == tid:
                self._readers_by_thread[tid] = self._readers_by_thread.get(tid, 0) + 1
                return
            if tid in self._readers_by_thread:
                self._readers_by_thread[tid] += 1
                return
            while self._writer_thread is not None or self._waiting_writers > 0:
                self._cond.wait()
            self._readers_by_thread[tid] = 1

    def release_shared(self) -> None:
        tid = get_ident()
        with self._cond:
            count = self._readers_by_thread.get(tid, 0)
            if count <= 1:
                self._readers_by_thread.pop(tid, None)
            else:
                self._readers_by_thread[tid] = count - 1
            if not self._readers_by_thread:
                self._cond.notify_all()

    def acquire_exclusive(self) -> None:
        tid = get_ident()
        with self._cond:
            if self._writer_thread == tid:
                self._writer_depth += 1
                return
            self._waiting_writers += 1
            try:
                while self._writer_thread is not None or bool(self._readers_by_thread):
                    self._cond.wait()
                self._writer_thread = tid
                self._writer_depth = 1
            finally:
                self._waiting_writers -= 1

    def release_exclusive(self) -> None:
        with self._cond:
            self._writer_depth -= 1
            if self._writer_depth <= 0:
                self._writer_depth = 0
                self._writer_thread = None
                self._cond.notify_all()


_local_locks_guard = Lock()
_local_locks: dict[tuple[int, str], tuple[_RWLock, int]] = {}


def user_withdrawal_lock_keys(user_id: str) -> tuple[int, int]:
    """Derive deterministic signed 32-bit advisory lock keys for one user."""
    digest = hashlib.sha256(f"combination_user_withdrawal\0{user_id}".encode()).digest()
    return (
        int.from_bytes(digest[0:4], "big", signed=True),
        int.from_bytes(digest[4:8], "big", signed=True),
    )


def acquire_user_withdrawal_lock(
    db: Session,
    user_id: str,
    *,
    exclusive: bool = False,
) -> None:
    """Acquire a transaction-scoped PG advisory lock for ``user_id`` (no-op outside PG).

    - ``exclusive=False`` (default): shared lock for HTTP/worker writes so same-user
      requests with different keys run concurrently.
    - ``exclusive=True``: exclusive lock for EVT-001 withdrawal processing.

    Lock hierarchy to prevent deadlocks:
      1. ``command_lock(user, idempotency_key)`` (HTTP shopping/event-card endpoints only)
      2. ``user_withdrawal_lock(user)`` (acquired here, BEFORE any user table row lock)
      3. Table row locks (``Shopping``, ``CardRun``, ``GenerationJob``, ``Combination``, ...)
    """
    if db.get_bind().dialect.name != "postgresql":
        return
    k1, k2 = user_withdrawal_lock_keys(user_id)
    fn = "pg_advisory_xact_lock" if exclusive else "pg_advisory_xact_lock_shared"
    db.execute(
        text(f"SELECT {fn}(CAST(:k1 AS integer), CAST(:k2 AS integer))"),
        {"k1": k1, "k2": k2},
    )


@contextmanager
def user_withdrawal_lock(
    db: Session,
    user_id: str,
    *,
    exclusive: bool = False,
) -> Iterator[None]:
    """Serialize user writes (shared) against EVT-001 cleanup (exclusive) on PG & SQLite."""
    bind = db.get_bind()
    if bind.dialect.name == "postgresql":
        acquire_user_withdrawal_lock(db, user_id, exclusive=exclusive)
        yield
        return

    engine = getattr(bind, "engine", bind)
    lock_id = (id(engine), user_id)
    with _local_locks_guard:
        lock, waiters = _local_locks.get(lock_id, (None, 0))
        if lock is None:
            lock = _RWLock()
        _local_locks[lock_id] = (lock, waiters + 1)

    if exclusive:
        lock.acquire_exclusive()
    else:
        lock.acquire_shared()
    try:
        yield
    finally:
        if exclusive:
            lock.release_exclusive()
        else:
            lock.release_shared()
        with _local_locks_guard:
            current_lock, waiters = _local_locks[lock_id]
            if waiters <= 1:
                del _local_locks[lock_id]
            else:
                _local_locks[lock_id] = (current_lock, waiters - 1)


def is_user_withdrawn(db: Session, user_id: str) -> bool:
    """Return True when ``user_id`` has any withdrawal state (BLOCKED, DONE, or FAILED)."""
    try:
        return (
            db.scalar(
                select(WithdrawnUser.user_id).where(WithdrawnUser.user_id == user_id)
            )
            is not None
        )
    except OperationalError as exc:
        # Synthetic SQLite unit test DBs (e.g. test_job_cancel.py) create custom tables
        # without Base.metadata. PostgreSQL always fails closed if the table is missing.
        if (
            db.get_bind().dialect.name == "sqlite"
            and "no such table: withdrawn_user" in str(exc).lower()
        ):
            return False
        raise


def ensure_user_not_withdrawn(
    db: Session,
    user_id: str,
    *,
    error_factory: Callable[[], Exception] | None = None,
    rollback_on_block: bool = True,
) -> None:
    """Reject withdrawn users with 401 UNAUTHORIZED (or custom domain exception)."""
    if is_user_withdrawn(db, user_id):
        if rollback_on_block and db.in_transaction():
            db.rollback()
        raise (error_factory() if error_factory is not None else Problem(401, "UNAUTHORIZED"))
