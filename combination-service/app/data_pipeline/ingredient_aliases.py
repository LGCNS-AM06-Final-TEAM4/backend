"""Reviewed-name lookup shared by ingredient matching and direct product search."""
import hashlib
import json
import re
from functools import lru_cache
from pathlib import Path

DICTIONARY=Path(__file__).resolve().parents[2] / 'data/curated/ingredient_synonyms.json'

def compact(value):
    return re.sub(r'\s+','',value or '').casefold()

def semantic_id(name):
    normalized=compact(name)
    return 'SEM-'+hashlib.sha1(normalized.encode('utf-8')).hexdigest()[:12] if normalized else None

@lru_cache(maxsize=1)
def entries():
    data=json.loads(DICTIONARY.read_text(encoding='utf-8'))
    lookup={}
    for entry in data['entries']:
        entry={**entry,'semantic_id':entry.get('semantic_id') or semantic_id(entry['canonical_name'])}
        for alias in [entry['canonical_name'],*entry['aliases']]:
            key=compact(alias)
            if key in lookup and lookup[key]['canonical_name']!=entry['canonical_name']:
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
    return entry['semantic_id'] if entry else semantic_id(compact(value))
