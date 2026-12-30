"""Pick where generation reads recipes and products. The API and the worker must agree."""

import logging

import httpx

from app.core.config import Settings, get_settings
from app.services import generation_samples
from app.services.combination_catalog import CatalogCandidateProvider
from app.services.generation_data import load_generation_data

log = logging.getLogger(__name__)


def recipe_inputs(settings: Settings):
    """Real recipes when a data file is set, samples when enabled, otherwise None."""
    if settings.generation_data_path:
        try:
            return load_generation_data(
                settings.generation_data_path, settings.generation_quantity_policy
            )
        except (OSError, ValueError) as error:
            log.error("Generation data cannot be read: %s", type(error).__name__)
            return None
    return generation_samples.sample_data() if settings.generation_sample_data else None


def create_candidates(settings: Settings | None = None):
    """--candidate-factory target. Refuses to start without a source, so no job is wasted."""
    settings = settings or get_settings()
    if settings.generation_data_path:
        data = recipe_inputs(settings)
        if data is None:
            raise RuntimeError("GENERATION_DATA_PATH cannot be read")
        return CatalogCandidateProvider(
            httpx.AsyncClient(
                base_url=settings.catalog_service_url, timeout=10, trust_env=False
            ),
            settings.internal_key,
            data.source.ingredients,
        )
    if settings.generation_sample_data:
        return generation_samples.create_candidates(settings)
    raise RuntimeError("Set GENERATION_DATA_PATH, or GENERATION_SAMPLE_DATA=true for local samples")
