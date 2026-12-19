# syntax=docker/dockerfile:1
# Python 서비스(combination) Dockerfile (멀티 스테이지). 로컬 compose(infra/local)와 배포(deploy.yml → ECR)가 같이 쓴다.
#   1단계(build): 가상환경에 라이브러리를 설치하고 pytest를 돌린다 (실패하면 이미지가 안 만들어짐).
#   2단계(run)  : 가상환경과 app 폴더만 옮긴다. 테스트 코드 · 테스트 도구 · pip 캐시는 최종 이미지에 없다.
# 빌드 컨텍스트는 레포 맨 위, 어떤 폴더인지는 MODULE 인자로 받는다. PYTHON_VERSION은 infra/local/versions.env 값.
# 무시 목록은 같은 폴더의 Dockerfile.dockerignore (combination-service 폴더만 보냄).
#   docker build -f docker/python/Dockerfile --build-arg PYTHON_VERSION=3.11 --build-arg MODULE=combination-service .

ARG PYTHON_VERSION

FROM python:${PYTHON_VERSION}-slim AS build
ARG MODULE
WORKDIR /src
RUN python -m venv /venv
COPY ${MODULE}/requirements.txt .
RUN --mount=type=cache,target=/root/.cache/pip /venv/bin/pip install -r requirements.txt
COPY ${MODULE}/pyproject.toml .
COPY ${MODULE}/app ./app
COPY ${MODULE}/tests ./tests
# 테스트 도구는 별도 가상환경에 설치해서 최종 이미지로 옮기는 /venv에 섞이지 않게 한다 (ai-ci와 같은 pytest 설치)
RUN --mount=type=cache,target=/root/.cache/pip \
    python -m venv /testvenv \
 && /testvenv/bin/pip install -r requirements.txt pytest pytest-asyncio \
 && /testvenv/bin/python -m pytest -q

FROM python:${PYTHON_VERSION}-slim
RUN useradd --system --uid 10001 app
WORKDIR /app
COPY --from=build /venv /venv
COPY --from=build /src/app ./app
ENV PATH="/venv/bin:$PATH" PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1
USER app
EXPOSE 8085
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8085"]
