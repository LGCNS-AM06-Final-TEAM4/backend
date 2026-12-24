from collections.abc import Generator
from functools import lru_cache
from threading import Lock

from fastapi import FastAPI, Request
from sqlalchemy import Engine, create_engine
from sqlalchemy.orm import DeclarativeBase, Session, sessionmaker

from app.core.config import Settings, get_settings

READINESS_TIMEOUT_SECONDS = 2
DB_CONNECT_TIMEOUT_SECONDS = 2
DB_STATEMENT_TIMEOUT_MS = 2000
DB_POOL_TIMEOUT_SECONDS = 2

_app_engine_lock = Lock()


class Base(DeclarativeBase):
    """Base ORM declarative model for the combination schema."""


def create_db_engine(
    settings: Settings,
    *,
    connect_timeout: int = DB_CONNECT_TIMEOUT_SECONDS,
    statement_timeout_ms: int = DB_STATEMENT_TIMEOUT_MS,
    pool_timeout: int = DB_POOL_TIMEOUT_SECONDS,
) -> Engine:
    return create_engine(
        settings.database_url,
        pool_pre_ping=True,
        pool_timeout=pool_timeout,
        connect_args={
            "connect_timeout": connect_timeout,
            "options": (
                f"-csearch_path={settings.db_schema} "
                f"-cstatement_timeout={statement_timeout_ms}"
            ),
        },
    )


@lru_cache
def get_engine() -> Engine:
    return create_db_engine(get_settings())


def get_app_engine(app: FastAPI | None = None) -> Engine:
    if app is None:
        return get_engine()
    app_settings = getattr(app.state, "settings", None)
    if app_settings is None:
        return get_engine()
    engine = getattr(app.state, "engine", None)
    if engine is None:
        with _app_engine_lock:
            engine = getattr(app.state, "engine", None)
            if engine is None:
                engine = create_db_engine(app_settings)
                app.state.engine = engine
    return engine


@lru_cache
def get_session_local() -> sessionmaker[Session]:
    return sessionmaker(
        autocommit=False,
        autoflush=False,
        bind=get_engine(),
    )


def get_db(request: Request) -> Generator[Session, None, None]:
    if getattr(request.app.state, "settings", None) is None:
        db = get_session_local()()
    else:
        db = sessionmaker(
            autocommit=False,
            autoflush=False,
            bind=get_app_engine(request.app),
        )()
    try:
        yield db
    finally:
        db.close()
