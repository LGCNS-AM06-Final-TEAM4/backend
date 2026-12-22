"""Reviewed-name lookup shared by ingredient matching and direct product search."""
import json
import os
import re
from functools import lru_cache
from pathlib import Path

DICTIONARY=Path(__file__).resolve().parents[2] / 'data/curated/ingredient_synonyms.json'


def dictionary_path():
    """Resolve deployment overrides without depending on the current directory."""
    explicit = os.getenv('INGREDIENT_SYNONYMS_PATH')
    if explicit:
        return Path(explicit).expanduser().resolve()
    data_root = os.getenv('COMBINATION_DATA_ROOT')
    if data_root:
        return (Path(data_root).expanduser() / 'ingredient_synonyms.json').resolve()
    return DICTIONARY

def compact(value):
    # Match JavaScript's whitespace set and toLowerCase(), including BOM.
    return re.sub(r'[\u0009-\u000d\u0020\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000\ufeff]+', '', value or '').lower()

@lru_cache(maxsize=1)
def entries():
    data=json.loads(dictionary_path().read_text(encoding='utf-8'))
    return load_entries(data)


def load_entries(data):
    """Validate reviewed dictionary entries using the exporter contract."""
    if not isinstance(data, dict) or not isinstance(data.get('entries'), list):
        raise ValueError('dictionary.entries must be an array')
    lookup={}
    for entry in data['entries']:
        if not isinstance(entry, dict):
            raise ValueError('dictionary entry must be an object')
        if not isinstance(entry.get('semantic_id'), str) or not compact(entry['semantic_id']):
            raise ValueError('Reviewed ingredient must declare a semantic_id')
        if not isinstance(entry.get('canonical_name'), str) or not compact(entry['canonical_name']):
            raise ValueError('canonical_name must be non-empty')
        if not isinstance(entry.get('aliases'), list):
            raise ValueError('aliases must be an array')
        for alias in [entry['canonical_name'],*entry['aliases']]:
            if not isinstance(alias, str) or not compact(alias):
                raise ValueError('ingredient alias must be non-empty')
            key=compact(alias)
            previous = lookup.get(key)
            if previous is not None and (previous['canonical_name'] != entry['canonical_name'] or previous['semantic_id'] != entry['semantic_id']):
                raise ValueError(f'Conflicting ingredient alias: {alias}')
            lookup[key]=entry
    return lookup

def canonical_name(value):
    entry=entries().get(compact(value))
    return compact(entry['canonical_name']) if entry else compact(value)

def entry_for(value):
    return entries().get(compact(value))

def semantic_id_for(value):
    entry=entry_for(value)
    return entry['semantic_id'] if entry else None
