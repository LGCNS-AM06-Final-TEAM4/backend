"""Check the real Docker ignore matcher using synthetic files only."""
import json
from pathlib import Path
import shutil
import subprocess
import tempfile


ALLOWED = (
    'combination-service/requirements.txt',
    'combination-service/pyproject.toml',
    'combination-service/app/main.py',
    'combination-service/app/nested/module.py',
    'combination-service/tests/test_example.py',
    'combination-service/scripts/example.mjs',
    'combination-service/data/curated/ingredient_synonyms.json',
    'combination-service/data/curated/recipe_review_policy.json',
    'combination-service/data/curated/recipe_manual_classification_decisions.json',
)
BLOCKED = (
    'dy-department-json-v1.1.0/products.jsonl',
    'by-department-json-v1.1.0/products.jsonl',
    'combination-service/dy-department-json-v1.1.0/products.jsonl',
    'combination-service/by-department-json-v1.1.0/products.jsonl',
    'combination-service/app/dy-department-json-v1.1.0/products.jsonl',
    'combination-service/tests/by-department-json-v1.1.0/products.jsonl',
    'combination-service/data/raw/products.jsonl',
    'combination-service/data/processed/products.jsonl',
    'combination-service/data/processed/reviews.jsonl',
    'combination-service/data/curated/unlisted.json',
    'combination-service/data/curated/private/nested.json',
    'combination-service/reports/private.json',
    'combination-service/unlisted.txt',
    'combination-service/.env',
    'combination-service/app/.env.local',
    'combination-service/app/__pycache__/module.pyc',
    'combination-service/tests/__pycache__/test_example.pyc',
    'combination-service/scripts/.env',
    'other-service/app/main.py',
    '.git/config',
)


def write_fixture(context):
    for relative in (*ALLOWED, *BLOCKED):
        file = context / relative
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(f'SYNTHETIC CONTEXT CHECK: {relative}\n', encoding='utf-8')


def verify_export(exported):
    actual = {file.relative_to(exported).as_posix() for file in exported.rglob('*') if file.is_file()}
    missing = set(ALLOWED) - actual
    unexpected = actual - set(ALLOWED)
    if missing or unexpected:
        raise RuntimeError(f'Docker context isolation failed: missing={sorted(missing)}, unexpected={sorted(unexpected)}')
    for relative in ALLOWED:
        expected = f'SYNTHETIC CONTEXT CHECK: {relative}\n'
        if (exported / relative).read_text(encoding='utf-8') != expected:
            raise RuntimeError(f'Unexpected exported contents: {relative}')
    return {'result': 'Docker context isolation OK', 'allowed_files': sorted(actual),
            'blocked_files': list(BLOCKED), 'real_product_data_used': False}


def main():
    if not shutil.which('docker'):
        raise SystemExit('Docker CLI and a running Docker daemon are required for context verification.')
    repository = Path(__file__).resolve().parents[2]
    rules = (repository / 'docker/python/Dockerfile.dockerignore').read_text(encoding='utf-8')
    with tempfile.TemporaryDirectory(prefix='docker-context-check-') as temporary:
        root = Path(temporary)
        context = root / 'context'
        context.mkdir()
        write_fixture(context)
        dockerfile = context / 'Probe.Dockerfile'
        dockerfile.write_text('FROM scratch\nCOPY . /\n', encoding='utf-8')
        # Exercise Dockerfile-specific precedence exactly as the production build.
        (context / 'Probe.Dockerfile.dockerignore').write_text(rules, encoding='utf-8')
        exported = root / 'exported'
        # No RUN instruction, base image download, real repository context, or container.
        subprocess.run(['docker', 'build', '--no-cache', '--progress=plain',
            '--file', str(dockerfile), '--output', f'type=local,dest={exported.as_posix()}',
            str(context)], check=True)
        print(json.dumps(verify_export(exported), ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
