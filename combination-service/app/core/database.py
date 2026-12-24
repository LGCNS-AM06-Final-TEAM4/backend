from collections.abc import Generator
from functools import lru_cache

from fastapi import Request
from sqlalchemy import Engine, create_engine
from sqlalchemy.orm import DeclarativeBase, Session, sessionmaker

from app.core.config import Settings, get_settings


class Base(DeclarativeBase):
    """Base ORM declarative model for the combination schema."""


@lru_cache
def get_engine() -> Engine:
    settings = get_settings()
    return create_engine(
        settings.database_url,
        pool_pre_ping=True,
        connect_args={"options": f"-csearch_path={settings.db_schema}"},
    )


@lru_cache
def get_session_local() -> sessionmaker[Session]:
    return sessionmaker(
        autocommit=False,
        autoflush=False,
        bind=get_engine(),
    )


@lru_cache
def _cached_engine(database_url: str, db_schema: str) -> Engine:
    return create_engine(
        database_url,
        pool_pre_ping=True,
        connect_args={"options": f"-csearch_path={db_schema}"},
    )


def make_session_local(settings: Settings) -> sessionmaker[Session]:
    engine = _cached_engine(settings.database_url, settings.db_schema)
    return sessionmaker(autocommit=False, autoflush=False, bind=engine)


def make_engine(settings: Settings) -> Engine:
    return _cached_engine(settings.database_url, settings.db_schema)


def get_db(request: Request) -> Generator[Session, None, None]:
    settings = request.app.state.combination_settings or get_settings()
    db = make_session_local(settings)()
    try:
        yield db
    finally:
        db.close()
