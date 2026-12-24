import asyncio
from unittest.mock import patch

import pytest

from app.core.config import Settings
from app.data_pipeline import ingredient_aliases
from app.main import create_app


def run_startup():
    app = create_app(Settings(_env_file=None, app_version='test', db_password='test'))

    async def start():
        async with app.router.lifespan_context(app):
            pass

    asyncio.run(start())


def test_dictionary_is_loaded_before_startup_completes():
    with patch('app.main.entries', return_value={}) as load:
        run_startup()
        load.assert_called_once_with()


@pytest.mark.parametrize('contents', [None, '{invalid-json',
    '{"entries":[{"canonical_name":"재료","aliases":[]}]}',
    ('{"entries":[{"canonical_name":"재료1","aliases":["공통"],"semantic_id":"SEM-1"},'
     '{"canonical_name":"재료2","aliases":["공통"],"semantic_id":"SEM-2"}]}')])
def test_bad_dictionary_prevents_startup(tmp_path, monkeypatch, contents):
    monkeypatch.delenv('INGREDIENT_SYNONYMS_PATH', raising=False)
    monkeypatch.delenv('COMBINATION_DATA_ROOT', raising=False)
    dictionary = tmp_path / 'dictionary.json'
    if contents is not None:
        dictionary.write_text(contents, encoding='utf-8')
    monkeypatch.setattr(ingredient_aliases, 'DICTIONARY', dictionary)
    ingredient_aliases.entries.cache_clear()
    try:
        with pytest.raises(RuntimeError, match='Ingredient dictionary load failed') as caught:
            run_startup()
        assert str(dictionary) in str(caught.value)
        assert isinstance(caught.value.__cause__, (OSError, ValueError))
    finally:
        ingredient_aliases.entries.cache_clear()
