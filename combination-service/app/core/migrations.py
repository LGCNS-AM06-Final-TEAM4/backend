from pathlib import Path

from sqlalchemy import Engine

MIGRATION_DIR = Path(__file__).resolve().parents[2] / "migrations"


def apply_postgres_migrations(engine: Engine) -> None:
    if engine.dialect.name != "postgresql":
        return
    with engine.begin() as connection:
        connection.exec_driver_sql(
            "SELECT pg_advisory_xact_lock(hashtext('yorijori_combination_migrations'))"
        )
        for path in sorted(MIGRATION_DIR.glob("[0-9]*_*.sql")):
            connection.exec_driver_sql(path.read_text(encoding="utf-8"))
