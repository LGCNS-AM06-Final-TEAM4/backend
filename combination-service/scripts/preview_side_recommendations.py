"""Synthetic end-to-end preview, isolated SQLite DB; --mode live explicitly calls OpenAI."""

import argparse
import asyncio
import json
import sys
from pathlib import Path

from sqlalchemy import create_engine
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session
from sqlalchemy.pool import StaticPool

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.core.config import Settings
from app.core.database import Base
from app.schemas.combination_detail import DetailContext
from app.schemas.combination_generation import CombinationGenerationInput
from app.services.combination_editor import render
from app.services.combination_generation import generate_completed_combination


async def preview(mode: str):
    root = Path(__file__).resolve().parents[1]
    request = CombinationGenerationInput.model_validate_json(
        (root / "tests/fixtures/combination/generation_input.json").read_text(encoding="utf-8")
    )
    # Explicit env path allows running from either repo root or combination-service.
    settings = Settings(_env_file=root / ".env", llm_mode=mode, db_password="unused-preview-db",
                        preference_service_url="")
    engine = create_engine("sqlite://", poolclass=StaticPool,
                           connect_args={"check_same_thread": False})
    try:
        # This engine is an isolated in-memory preview, never the configured production DB.
        Base.metadata.create_all(engine)
        with Session(engine) as db:
            row = await generate_completed_combination(db, request, settings)
            products = request.mainProducts + [candidate.product for candidate in request.sideCandidates]
            detail = render(row.calculation, DetailContext.model_validate(row.context), products)
            print(json.dumps({"fixtureKind": "SYNTHETIC_ONLY", "data": detail.model_dump(mode="json")},
                             ensure_ascii=False, indent=2))
    finally:
        engine.dispose()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=["mock", "live"], default="mock")
    args = parser.parse_args()
    try:
        asyncio.run(preview(args.mode))
    except (ValueError, OSError, SQLAlchemyError) as error:
        # API exceptions may contain credentials, headers, or input; never print their bodies.
        print(f"Preview failed: {getattr(error, 'code', type(error).__name__)}", file=sys.stderr)
        sys.exit(1)
