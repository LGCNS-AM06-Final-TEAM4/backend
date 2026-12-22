import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {publishOutput} from '../scripts/publish_output.mjs';
import {ingredientLookup} from '../scripts/ingredient_dictionary.mjs';

test('exporter dictionary rejects missing, empty, and invalid semantic IDs', () => {
  for (const semantic_id of [undefined, null, '', '   ', 123]) {
    assert.throws(() => ingredientLookup({entries: [{canonical_name: '테스트 재료', aliases: [], semantic_id}]}), /semantic_id/);
  }
  assert.throws(() => ingredientLookup({entries: [
    {canonical_name: '첫재료', aliases: ['공통'], semantic_id: 'SEM-1'},
    {canonical_name: '둘째재료', aliases: ['공통'], semantic_id: 'SEM-2'},
  ]}), /Conflicting ingredient alias/);
});

const files = {'recipe.jsonl': 'new recipes\n', 'recipe_ingredient.jsonl': 'new ingredients\n',
  'referenced_ingredient_concepts.jsonl': 'new concepts\n', 'manifest.json': '{"generation":2}\n'};

function scenario(run) {
  const parent = fs.mkdtempSync(path.join(os.tmpdir(), 'publish-output-'));
  const out = path.join(parent, 'output');
  fs.mkdirSync(out);
  const previous = Object.fromEntries(Object.keys(files).map(file => [file, `old ${file}\n`]));
  for (const [file, contents] of Object.entries(previous)) fs.writeFileSync(path.join(out, file), contents);
  try { run({parent, out, previous}); }
  finally { fs.rmSync(parent, {recursive: true, force: true}); }
}

function assertOutput(out, expected) {
  assert.deepEqual(fs.readdirSync(out).sort(), Object.keys(expected).sort());
  for (const [file, contents] of Object.entries(expected)) {
    assert.equal(fs.readFileSync(path.join(out, file), 'utf8'), contents);
  }
}

test('staging write failure preserves all previous files and removes temporary files', () => scenario(({parent, out, previous}) => {
  let writes = 0;
  const io = {...fs, writeFileSync(...args) {
    if (++writes === 2) throw new Error('simulated disk full');
    return fs.writeFileSync(...args);
  }};
  assert.throws(() => publishOutput(out, files, io), /simulated disk full/);
  assertOutput(out, previous);
  assert.deepEqual(fs.readdirSync(parent), ['output']);
}));

test('publication rename failure restores previous directory and removes temporary files', () => scenario(({parent, out, previous}) => {
  const io = {...fs, renameSync(from, to) {
    if (path.basename(from) === 'next') throw new Error('simulated rename denied');
    return fs.renameSync(from, to);
  }};
  assert.throws(() => publishOutput(out, files, io), /simulated rename denied/);
  assertOutput(out, previous);
  assert.deepEqual(fs.readdirSync(parent), ['output']);
}));

test('successful publication replaces complete directory and removes backup', () => scenario(({parent, out}) => {
  publishOutput(out, files);
  assertOutput(out, files);
  assert.deepEqual(fs.readdirSync(parent), ['output']);
}));

test('unrelated output files are preserved and publication is rejected', () => scenario(({parent, out, previous}) => {
  fs.writeFileSync(path.join(out, 'notes.txt'), 'keep');
  assert.throws(() => publishOutput(out, files), /unrelated files/);
  assertOutput(out, {...previous, 'notes.txt': 'keep'});
  assert.deepEqual(fs.readdirSync(parent), ['output']);
}));

test('concurrent writer lock leaves existing output and lock untouched', () => scenario(({out, previous}) => {
  fs.mkdirSync(`${out}.lock`);
  assert.throws(() => publishOutput(out, files), {code: 'EEXIST'});
  assertOutput(out, previous);
  assert.ok(fs.existsSync(`${out}.lock`));
}));

test('failed rollback retains recoverable backup', () => scenario(({parent, out, previous}) => {
  const io = {...fs, renameSync(from, to) {
    if (path.basename(from) === 'next' || path.basename(from) === 'previous') throw new Error('simulated rename denied');
    return fs.renameSync(from, to);
  }};
  assert.throws(() => publishOutput(out, files, io), /previous output preserved/);
  const retained = fs.readdirSync(parent).find(name => name.startsWith('.output.tmp-'));
  assert.ok(retained);
  assertOutput(path.join(parent, retained, 'previous'), previous);
}));
