"""Publish an identifier-only report generation, with rollback on caught errors."""
from dataclasses import asdict
import json
from pathlib import Path
import os
import shutil
import tempfile

REPORT_FILES = {'validation-results.jsonl', 'validation-errors.jsonl',
                'recommendation-exclusions.jsonl', 'review-required.jsonl', 'summary.json'}


def _jsonl(rows):
    return ''.join(json.dumps(asdict(row), ensure_ascii=False, sort_keys=True) + '\n' for row in rows)


def publish_reports(run, output):
    if Path(output).is_symlink():
        raise ValueError('Report output cannot be a symbolic link')
    output = Path(output).resolve()
    output.parent.mkdir(parents=True, exist_ok=True)
    if output.exists() and (output.is_symlink() or not output.is_dir()
                            or any(file.name not in REPORT_FILES or not file.is_file() or file.is_symlink() for file in output.iterdir())):
        raise ValueError('Use a dedicated report directory containing only validation report files')
    errors = [finding for result in run.products for finding in result.errors] + run.additional_errors
    excluded = [finding for result in run.products for finding in result.recommendation_exclusions]
    reviews = [finding for result in run.products for finding in result.review_required] + run.additional_reviews
    files = {'validation-results.jsonl': _jsonl(run.products), 'validation-errors.jsonl': _jsonl(errors),
        'recommendation-exclusions.jsonl': _jsonl(excluded), 'review-required.jsonl': _jsonl(reviews),
        'summary.json': json.dumps(run.summary, ensure_ascii=False, sort_keys=True, indent=2) + '\n'}
    lock = output.with_name(output.name + '.lock')
    lock.mkdir()
    staging = None
    moved = False
    published = False
    restored = False
    try:
        staging = Path(tempfile.mkdtemp(prefix=f'.{output.name}.tmp-', dir=output.parent))
        next_output, previous = staging / 'next', staging / 'previous'
        next_output.mkdir()
        for name, content in files.items():
            (next_output / name).write_text(content, encoding='utf-8')
        if output.exists():
            os.replace(output, previous)
            moved = True
        try:
            os.replace(next_output, output)
            published = True
        except OSError as error:
            if moved:
                try:
                    os.replace(previous, output)
                    restored = True
                except OSError as restore_error:
                    raise RuntimeError(f'Report restore failed; previous output retained at {previous}') from restore_error
            raise error
    finally:
        try:
            if staging is not None and (not moved or published or restored):
                shutil.rmtree(staging)
        finally:
            lock.rmdir()
