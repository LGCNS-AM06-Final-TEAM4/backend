# syntax=docker/dockerfile:1
# Python 서비스(combination) Dockerfile (멀티 스테이지).
#   1단계(build): 가상환경에 라이브러리를 설치하고 단위 테스트를 돌린다 (실패하면 이미지가 안 만들어짐).
#   2단계(run)  : 가상환경과 app 폴더만 옮긴다. 테스트 코드 · pip 캐시는 최종 이미지에 없다.
# 빌드 컨텍스트는 레포 맨 위(../..), 어떤 폴더인지는 MODULE 인자로 받는다.

ARG PYTHON_VERSION

FROM python:${PYTHON_VERSION}-slim AS build
ARG MODULE
WORKDIR /src
RUN python -m venv /venv
COPY ${MODULE}/requirements.txt .
RUN --mount=type=cache,target=/root/.cache/pip /venv/bin/pip install -r requirements.txt
COPY ${MODULE}/app ./app
COPY ${MODULE}/tests ./tests
RUN /venv/bin/python -m unittest discover -s tests -t . -v

FROM python:${PYTHON_VERSION}-slim
RUN useradd --system --uid 10001 app
WORKDIR /app
COPY --from=build /venv /venv
COPY --from=build /src/app ./app
ENV PATH="/venv/bin:$PATH" PYTHONUNBUFFERED=1
USER app
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8085"]
