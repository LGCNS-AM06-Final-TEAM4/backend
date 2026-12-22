import assert from 'node:assert/strict';

export const compact = value => value.replace(/\s/g, '').toLowerCase();

export function ingredientLookup(dictionary) {
  assert(dictionary && Array.isArray(dictionary.entries), 'dictionary.entries must be an array');
  const lookup = new Map();
  for (const entry of dictionary.entries) {
    assert(entry && typeof entry === 'object', 'dictionary entry must be an object');
    assert(typeof entry.semantic_id === 'string' && compact(entry.semantic_id), 'Reviewed ingredient must declare a semantic_id');
    assert(typeof entry.canonical_name === 'string' && compact(entry.canonical_name), 'canonical_name must be non-empty');
    assert(Array.isArray(entry.aliases), 'aliases must be an array');
    for (const alias of [entry.canonical_name, ...entry.aliases]) {
      assert(typeof alias === 'string' && compact(alias), 'ingredient alias must be non-empty');
      const key = compact(alias);
      const previous = lookup.get(key);
      assert(!previous || (previous.canonical_name === entry.canonical_name && previous.semantic_id === entry.semantic_id), `Conflicting ingredient alias: ${alias}`);
      lookup.set(key, entry);
    }
  }
  return lookup;
}
