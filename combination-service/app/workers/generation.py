"""Container entry point: python -m app.workers.generation --candidate-factory module:function."""

import argparse
import asyncio
import importlib
import logging

from app.core.config import get_settings
from app.core.database import get_session_local
from app.services.generation_download import download_until_ready
from app.services.job_repository import JobRepository
from app.services.job_worker import run_one
from app.services.side_sources import SideSource

log = logging.getLogger(__name__)


async def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--candidate-factory", required=True)
    parser.add_argument("--once", action="store_true")
    args = parser.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
    settings = get_settings()
    if settings.generation_data_bucket:
        await download_until_ready(settings)
    module, function = args.candidate_factory.split(":", 1)
    candidates = getattr(importlib.import_module(module), function)()
    repository = JobRepository(get_session_local())
    sides = SideSource(settings, repository.record_ai_call) if settings.preference_service_url else None
    log.info("Generation worker started candidates=%s", args.candidate_factory)
    if sides is None:
        log.warning("PREFERENCE_SERVICE_URL is empty; combinations have no snack or drink recommendations")
    while True:
        try:
            worked = await run_one(repository, candidates, sides)
        except Exception:
            log.exception("Storage unavailable; durable jobs remain recoverable")
            if args.once:
                raise
            worked = False
        if args.once:
            return
        if not worked:
            await asyncio.sleep(1)


if __name__ == "__main__":
    asyncio.run(main())
