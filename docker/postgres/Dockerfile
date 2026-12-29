# 공식 postgres 이미지 + 피드 검색용 확장 pg_bigm (로컬 compose와 테스트용. AWS는 RDS가 확장을 제공한다)
# 버전과 소스 해시는 infra/local/versions.env에서 받는다.
# 데이터 볼륨을 그대로 쓰려면 정렬 규칙이 같아야 해서 alpine이 아닌 기본(Debian) 이미지를 쓴다.
ARG POSTGRES_VERSION

FROM postgres:${POSTGRES_VERSION} AS build
ARG PG_BIGM_VERSION
ARG PG_BIGM_SHA256
# postgresql-server-dev는 헤더만 꺼내 쓴다. 그대로 설치하면 쓰지 않는 clang · llvm까지 약 200MB를 받는다
RUN apt-get update \
 && apt-get install -y --no-install-recommends ca-certificates curl gcc libc6-dev libicu-dev make \
 && cd /tmp \
 && apt-get download "postgresql-server-dev-${PG_MAJOR}" \
 && dpkg -x postgresql-server-dev-*.deb / \
 && curl -fsSL -o /tmp/pg_bigm.tar.gz \
      "https://github.com/pgbigm/pg_bigm/archive/refs/tags/v${PG_BIGM_VERSION}.tar.gz" \
 && echo "${PG_BIGM_SHA256}  /tmp/pg_bigm.tar.gz" | sha256sum -c - \
 && mkdir /tmp/pg_bigm \
 && tar -xzf /tmp/pg_bigm.tar.gz -C /tmp/pg_bigm --strip-components=1 \
 && make -C /tmp/pg_bigm USE_PGXS=1 with_llvm=no \
      PG_CONFIG="/usr/lib/postgresql/${PG_MAJOR}/bin/pg_config" DESTDIR=/out install

FROM postgres:${POSTGRES_VERSION}
COPY --from=build /out/ /
