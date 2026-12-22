"""Build the shared Docker image and check its real lifespan and health route."""
import shutil
import subprocess
import sys
import time
import uuid
from pathlib import Path


def main():
    if not shutil.which('docker'):
        raise SystemExit('Docker CLI and a running Docker daemon are required.')
    repository = Path(__file__).resolve().parents[2]
    subprocess.run([sys.executable, str(Path(__file__).with_name('check_build_context.py'))], check=True)
    image = 'yorijori-combination:review-check'
    container = 'combination-check-' + uuid.uuid4().hex[:12]

    def docker(*args, **kwargs):
        return subprocess.run(['docker', *args], cwd=repository, check=True, **kwargs)

    docker('build', '-f', 'docker/python/Dockerfile', '--build-arg', 'PYTHON_VERSION=3.11',
           '--build-arg', 'MODULE=combination-service', '-t', image, '.')
    # Do not expose a host port, mount source data, or use real credentials.
    try:
        docker('run', '--detach', '--name', container, '--env', 'DB_PASSWORD=smoke-test-only',
               '--env', 'LLM_MODE=mock', image)
        check = (
            "import json,shutil,urllib.request; "
            "from pathlib import Path; "
            "assert shutil.which('node') is None; "
            "assert Path('/app/data/curated/ingredient_synonyms.json').is_file(); "
            "assert not Path('/src/tests').exists(); "
            "body=json.load(urllib.request.urlopen('http://127.0.0.1:8085/health',timeout=2)); "
            "assert body['status']=='UP',body; print('container health and runtime data OK')"
        )
        for attempt in range(30):
            result = subprocess.run(['docker', 'exec', container, 'python', '-c', check],
                                    capture_output=True, text=True, timeout=10)
            if result.returncode == 0:
                print(result.stdout.strip())
                return
            time.sleep(1)
        subprocess.run(['docker', 'logs', container], check=False)
        raise RuntimeError('Container did not pass the startup/health check.')
    finally:
        subprocess.run(['docker', 'rm', '--force', container], capture_output=True, check=False)


if __name__ == '__main__':
    main()
