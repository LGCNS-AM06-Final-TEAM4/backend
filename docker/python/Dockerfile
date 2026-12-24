# syntax=docker/dockerfile:1
# Python 서비스(combination) Dockerfile (멀티 스테이지). 로컬 compose(infra/local)와 배포(deploy.yml → ECR)가 같이 쓴다.
#   1단계(build): 가상환경에 라이브러리를 설치하고 pytest를 돌린다 (실패하면 이미지가 안 만들어짐).
#   2단계(run)  : 가상환경과 app, 기동 필수 사전만 옮긴다. Node·테스트 도구는 포함하지 않는다.
# Node exporter는 개발/오프라인 정제 도구다. API 런타임은 exporter를 호출하지 않으며 Node가 필요 없다.
# 빌드 컨텍스트는 레포 맨 위, 어떤 폴더인지는 MODULE 인자로 받는다. PYTHON_VERSION은 infra/local/versions.env 값.
# 무시 목록은 같은 폴더의 Dockerfile.dockerignore (combination-service 폴더만 보냄).
#   docker build -f docker/python/Dockerfile --build-arg PYTHON_VERSION=3.11 --build-arg MODULE=combination-service .

ARG PYTHON_VERSION=3.11

FROM node:22-bookworm-slim AS node-tools

FROM python:${PYTHON_VERSION}-slim AS build
ARG MODULE
# 저장소와 같은 깊이(<저장소>/<서비스>/app)로 둔다. 한 단계 얕으면 "출력 폴더가 저장소 밖인지" 보는 코드가
# 저장소를 /로 잘못 알아 테스트가 실패한다 (app/data_pipeline/s3_catalog_batch.py의 parents[3])
WORKDIR /src/${MODULE}
COPY --from=node-tools /usr/local/bin/node /usr/local/bin/node
RUN apt-get update && apt-get install -y --no-install-recommends libstdc++6 \
 && rm -rf /var/lib/apt/lists/*
RUN python -m venv /venv
COPY ${MODULE}/requirements.txt .
RUN --mount=type=cache,target=/root/.cache/pip /venv/bin/pip install -r requirements.txt
COPY ${MODULE}/pyproject.toml .
COPY ${MODULE}/app ./app
COPY ${MODULE}/tests ./tests
COPY ${MODULE}/scripts ./scripts
COPY ${MODULE}/migrations ./migrations
COPY ${MODULE}/data/curated/ingredient_synonyms.json \
     ${MODULE}/data/curated/recipe_review_policy.json \
     ${MODULE}/data/curated/recipe_manual_classification_decisions.json ./data/curated/
# 테스트 도구는 별도 가상환경에 설치해서 최종 이미지로 옮기는 /venv에 섞이지 않게 한다 (ai-ci와 같은 pytest 설치)
RUN --mount=type=cache,target=/root/.cache/pip \
    python -m venv /testvenv \
 && /testvenv/bin/pip install -r requirements.txt pytest pytest-asyncio \
 && node --test tests/test_publish_output.mjs \
 && /testvenv/bin/python -m pytest -q \
     --ignore=tests/test_s3_catalog_batch.py \
     --ignore=tests/test_catalog_release_integration.py

FROM python:${PYTHON_VERSION}-slim
RUN useradd --system --uid 10001 app
ARG MODULE
WORKDIR /app
COPY --from=build /venv /venv
COPY --from=build /src/${MODULE}/app ./app
COPY --from=build /src/${MODULE}/migrations ./migrations
COPY --from=build /src/${MODULE}/data/curated/ingredient_synonyms.json ./data/curated/ingredient_synonyms.json
ENV PATH="/venv/bin:$PATH" PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1
USER app
EXPOSE 8085
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8085"]
