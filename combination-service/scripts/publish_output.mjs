import fs from 'node:fs';
import path from 'node:path';

// Stage a complete generation on the same filesystem. On a caught publication
// error, restore the previous directory; never replace individual live files.
// This is rollback protection, not a transaction across process/power failure.
export function publishOutput(directory, files, io = fs) {
  const out = path.resolve(directory);
  const parent = path.dirname(out);
  const name = path.basename(out);
  io.mkdirSync(parent, {recursive: true});
  const lock = `${out}.lock`;
  io.mkdirSync(lock); // Concurrent writers must not replace each other's backup.
  let staging;
  let movedPrevious = false;
  let published = false;
  let restored = false;
  try {
    staging = io.mkdtempSync(path.join(parent, `.${name}.tmp-`));
    const next = path.join(staging, 'next');
    const previous = path.join(staging, 'previous');
    io.mkdirSync(next);
    for (const [file, contents] of Object.entries(files)) {
      if (path.basename(file) !== file) throw new Error('Output filenames must be basenames');
      io.writeFileSync(path.join(next, file), contents, 'utf8');
    }
    if (io.existsSync(out)) {
      if (io.lstatSync(out).isSymbolicLink() || !io.statSync(out).isDirectory()) {
        throw new Error('Output must be a regular directory');
      }
      if (io.readdirSync(out).some(file => !Object.hasOwn(files, file))) {
        throw new Error('Output directory contains unrelated files; use a dedicated export directory');
      }
      io.renameSync(out, previous);
      movedPrevious = true;
    }
    try {
      io.renameSync(next, out);
      published = true;
    } catch (error) {
      if (movedPrevious) {
        try {
          io.renameSync(previous, out);
          restored = true;
        } catch (restoreError) {
          throw new AggregateError([error, restoreError], `Restore failed; previous output preserved at ${previous}`);
        }
      }
      throw error;
    }
  } finally {
    // Keep the backup if rollback itself failed, rather than deleting user data.
    try {
      if (staging && (!movedPrevious || published || restored)) {
        io.rmSync(staging, {recursive: true, force: true});
      }
    } finally {
      io.rmdirSync(lock);
    }
  }
}
