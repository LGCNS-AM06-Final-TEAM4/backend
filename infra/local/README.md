# 로컬 개발 환경 (docker compose)

내 컴퓨터에서 요리조리 백엔드 전체(공통 서버 3개 + 업무 서비스 6개 + PostgreSQL · Valkey)를 띄우는 방법이에요.
AWS(ECS Fargate)와 같은 구조를 작게 줄여 놓았어요. 로컬 compose 관련 파일은 모두 이 폴더(`infra/local/`)에 있어요.

## 0. 예전 `docker-compose.local.yml`을 쓰던 분

예전 루트 compose는 컨테이너 이름을 `yorijori-postgres` 같은 고정 이름으로 쓰고 `127.0.0.1`의 5432 · 6379 · 8080 등을 차지해요.
띄워 둔 채로 새 설정을 받으면 포트가 겹쳐서 새 compose가 실패해요. 먼저 예전 컨테이너를 내려 주세요.

**pull 하기 전** (레포 맨 위에서, 예전 파일이 아직 있을 때)

```bash
docker compose -f docker-compose.local.yml --profile full down
```

**이미 pull 해서 예전 파일이 없다면** (없는 이름은 `No such container`가 나와도 괜찮아요)

```bash
docker rm -f yorijori-postgres yorijori-valkey yorijori-config-server yorijori-eureka-server yorijori-gateway \
  yorijori-identity-service yorijori-catalog-service yorijori-preference-service yorijori-order-service \
  yorijori-community-service yorijori-combination-service
```

- 새 compose는 예전 볼륨을 쓰지 않아요. 로컬 DB · Valkey는 새로 만들어져요(스키마 · 계정도 새 `.env` 비밀번호로 다시 생성).
- 예전 볼륨을 지우고 싶으면: `docker volume rm backend_postgres_data backend_valkey_data`
  (앞부분 `backend`는 레포를 클론한 폴더 이름이에요. 다르면 `docker volume ls | grep _data`로 확인)
- `docker rm -f`로 지웠다면 예전 네트워크도 남아 있어요. 지우려면: `docker network rm backend_default`
- 예전 루트 `.env`는 새 compose가 읽지 않아요. 아래 2절대로 `infra/local/.env`를 새로 만들어요.

## 1. 준비

| 필요한 것 | 확인 |
|---|---|
| Docker Desktop (Compose v2.20 이상) | `docker compose version` |
| Docker 메모리 6GB 이상 권장 | 전부 띄우면 약 4.6GB를 써요 |
| Windows는 Git Bash 또는 WSL | 이 문서의 명령은 PowerShell과 명령 프롬프트에서 그대로 동작하지 않아요 |

config 레포는 없어도 돼요. Config Server는 기본으로 레포 안 `config-server/src/main/resources/config-repo`를 읽어요.
팀 config 레포를 backend 옆에 클론해 그 설정으로 띄우려면 `.env`에 `CONFIG_REPO_DIR=../../../config`를 적어요.

```
작업폴더/
├── backend/     ← 이 레포
└── config/      ← (선택) CONFIG_REPO_DIR로 지정할 때만
```

## 2. 처음 한 번

```bash
cd backend/infra/local
scripts/init-env.sh
```

`.env.example`을 복사해서 `.env`를 만들고, DB · Valkey 비밀번호 8개와 JWT 서명 키, 내부 API 공유 키, 검색 서명 키를 각각 랜덤 값으로 채워요(값은 화면에 안 찍혀요, 권한 600).
선택 항목(`LLM_MODE`, `CONFIG_REPO_DIR` 등)은 주석 그대로라 필요할 때 `.env`에서 직접 풀어요.

- `.env`가 이미 있으면 아무것도 바꾸지 않고 멈춰요. DB 계정은 처음 만들 때의 비밀번호를 기억하기 때문이에요.
  기존 DB · Valkey 비밀번호는 그대로 두세요. `JWT_SECRET`이 없거나 UTF-8 기준 32바이트보다 짧으면 해당 항목만 `openssl rand -hex 32`로 만든 값으로 채워요. 기존 키가 32바이트 이상이면 그대로 사용해요.
- 손으로 만들 때는 `.env.example`을 복사한 뒤 DB · Valkey 비밀번호는 `openssl rand -hex 16`으로, `JWT_SECRET`, `INTERNAL_API_KEY`, `SEARCH_TOKEN_KEY`는 `openssl rand -hex 32`로 각각 채워요.
- `JWT_SECRET`은 `openssl rand -hex 32`가 출력한 64자리 문자열을 그대로 사용해요. Identity와 Gateway는 같은 값을 사용하고, 각각 기동할 때 UTF-8 기준 32바이트 이상인지 확인해요.
- `INTERNAL_API_KEY`는 서비스끼리 내부 API(`/internal/**`)를 부를 때 쓰는 공유 키예요. 업무 서비스 6개에 같은 값을 넘기고 gateway에는 넘기지 않아요. 업무 서비스 대부분이 이 키를 읽으니, 값을 바꾸면 업무 서비스를 모두 다시 띄워요. 비어 있어도 서비스는 뜨지만 내부 호출이 401이 돼서, 피드 작성자 사진이 `null`로 나오고 기존 회원의 로그인이 503으로 실패해요. 기존 `.env`에 없으면 `openssl rand -hex 32`로 만든 값을 한 줄 추가한 뒤 업무 서비스를 다시 띄워요.
- 기존 회원이 다시 로그인하려면 preference-service도 켜져 있어야 해요. identity-service가 로그인할 때 온보딩 완료 여부를 물어보기 때문이에요(PR #156부터). 꺼져 있으면 로그인이 503이에요.
- `SEARCH_TOKEN_KEY`는 catalog-service가 최근 검색어 ETag와 검색 토큰에 서명할 때 쓰는 키예요. catalog-service에만 넘겨요. Base64로 풀어 32바이트 이상이어야 하는데, `openssl rand -hex 32` 결과를 그대로 넣으면 돼요. 비어 있어도 서비스는 뜨지만 최근 검색어 조회와 삭제가 503이 돼요. 기존 `.env`에 없으면 한 줄 추가한 뒤 catalog-service를 다시 띄워요.
- 상품 검색은 preference-service도 켜져 있어야 하고, DB의 `catalog.dictionary_release`에 `stack.yml`의 `SEARCH_DICTIONARY_VERSION`과 같은 버전이 `PUBLISHED`로 들어 있어야 해요. 이 행은 아직 자동으로 들어가지 않고, 없으면 설정이 있어도 검색이 503이에요.
- `--profile identity` 또는 `--profile all`로 띄우기 전에 `GOOGLE_CLIENT_ID`와 `GOOGLE_CLIENT_SECRET`을 모두 채워요. 기존 `.env`에 항목이 없으면 두 항목을 직접 추가해요. Identity는 둘 중 하나라도 비어 있으면 시작하지 않아요. 초기화 스크립트는 두 값을 빈 칸으로 남겨요.
- Google 로그인을 쓰지 않으면 두 값에 `local` 같은 아무 값이나 넣어도 떠요(로그인만 안 돼요). `docker compose up -d postgres valkey`에는 JWT와 Google 설정이 필요 없어요. Gateway 기동에는 JWT 키가 필요해요.
- Gateway는 기본적으로 Eureka에서 `lb://combination-service`로 combination을 찾아요. `COMBINATION_SERVICE_URI`를 명시하면 고정 주소를 쓸 수 있어요. order-service의 기본값은 계속 `http://combination-service:8085`예요.

`.env`는 git에 올라가지 않아요(`.gitignore`). 절대 커밋하지 마세요.

## 3. 띄우기 · 내리기

명령은 모두 `infra/local` 폴더에서 실행해요.
공통(config · eureka · gateway · postgres · valkey)은 항상 뜨고, 업무 서비스는 `--profile`로 고른 것만 떠요.

| 하고 싶은 것 | 명령 |
|---|---|
| 전부 띄우기 | `docker compose --profile all up -d --build` |
| 공통 + identity만 | `docker compose --profile identity up -d --build` |
| 여러 개 | `docker compose --profile identity --profile catalog up -d --build` |
| DB · 캐시만 | `docker compose up -d postgres valkey` |
| 상태 보기 | `docker compose --profile all ps` |
| 로그 보기 | `docker compose logs -f identity-service` |
| 코드 고친 서비스만 다시 빌드 | `docker compose --profile identity up -d --build identity-service` |
| 지표 화면까지 (4-1절) | `docker compose --profile all --profile monitoring up -d --build` |
| **내리기** | `docker compose --profile all down` |
| 내리고 DB · Valkey 데이터까지 지우기 | `docker compose --profile all down -v` |

> ⚠️ 내릴 때도 `--profile all`을 붙여요. 빼면 공통 5개만 꺼지고 업무 서비스는 계속 떠 있어요.

프로필 이름: `identity` · `catalog` · `preference` · `order` · `community` · `combination` · `all` · `monitoring`(`all`에 들어 있지 않아요)

레포 맨 위에서 실행하고 싶으면 `-f`로 파일을 지정해요: `docker compose -f infra/local/docker-compose.yml --profile all up -d --build`

### 이미 만든 DB에 `pg_bigm` 넣기 (한 번)

피드 검색에 쓰는 확장이에요. DB를 처음 만들 때는 자동으로 설치되지만, 그 전에 만든 DB에는 없어요. **데이터를 지우지 않고** 아래를 한 번 실행해요. 처음에는 이미지를 만드느라 몇 분 걸릴 수 있어요.

```bash
docker compose up -d --build --wait postgres
docker compose exec postgres psql -U postgres -d yorijori -c "CREATE EXTENSION IF NOT EXISTS pg_bigm WITH SCHEMA community"
docker compose exec postgres psql -U community_svc -d yorijori -c "SELECT show_bigm('김밥')"
```

마지막 결과에 `김밥`이 있으면 됐어요. `down -v`는 데이터를 지우니 쓰지 않아요.

## 3-1. IntelliJ로 서비스를 개발할 때

한 서비스를 고치면서 디버거를 쓰고 싶을 때는 DB · 캐시만 Docker로 띄우고, 그 서비스는 IntelliJ에서 실행해요.

**① Docker에서 DB · 캐시만 띄우기**

```bash
docker compose up -d postgres valkey
```

**② IntelliJ 실행 설정(Run Configuration) → Environment variables에 넣기** (identity 예시)

```
DB_PASSWORD=(.env의 IDENTITY_DB_PASSWORD 값)
REDIS_PASSWORD=(.env의 REDIS_PASSWORD 값)
JWT_SECRET=(.env의 JWT_SECRET 값)
GOOGLE_CLIENT_ID=(.env의 GOOGLE_CLIENT_ID 값)
GOOGLE_CLIENT_SECRET=(.env의 GOOGLE_CLIENT_SECRET 값)
INTERNAL_API_KEY=(.env의 INTERNAL_API_KEY 값)
EUREKA_CLIENT_ENABLED=false
```

- 비밀번호는 서비스마다 달라요: catalog면 `CATALOG_DB_PASSWORD`, order면 `ORDERS_DB_PASSWORD` 값을 `DB_PASSWORD`에 넣어요. catalog는 `SEARCH_TOKEN_KEY`도 넣어요.
- 주소는 안 넣어도 돼요. 서비스 `application.yml`의 기본값이 `localhost`예요.
- `EUREKA_CLIENT_ENABLED=false`면 Eureka 없이 혼자 떠요. Config Server를 안 띄웠다는 경고(`localhost:8888`)는 나와도 서비스는 정상으로 떠요.
- 실행 설정을 git에 올리지 마세요 (비밀번호가 들어 있어요). IntelliJ EnvFile 플러그인으로 `.env`를 읽게 해도 돼요.

**③ 확인**: gateway를 거치지 않고 서비스에 바로 요청해요. 예) http://localhost:8081/actuator/health

> Config · Eureka도 필요하면 `docker compose up -d postgres valkey config-server eureka-server` 로 같이 띄우고,
> 환경변수에서 `EUREKA_CLIENT_ENABLED=false`를 빼요.

combination(Python)을 compose 없이 실행하는 방법은 `docs/개발환경.md` 6절을 봐요.

## 4. 잘 떴는지 확인

처음 빌드는 몇 분 걸려요. `docker compose --profile all ps -a`에서 모두 `(healthy)`가 되면 아래를 확인해요. `-a`를 빼면 시작하다 멈춘 서비스가 목록에 안 보여요.

| 확인 | 주소 | 기대 결과 |
|---|---|---|
| Eureka 대시보드 | http://localhost:8761 | 띄운 Java 서비스와 `COMBINATION-SERVICE`가 IP로 등록됨 |
| gateway 상태 | http://localhost:8080/actuator/health | `{"status":"UP"}` |
| gateway → combination (토큰 없이 GET) | http://localhost:8080/api/v1/combinations/health | HTTP 401 (로그인 토큰이 필요한 경로라 정상이에요) |
| gateway → combination (유효한 Bearer 토큰으로 GET) | http://localhost:8080/api/v1/combinations/health | HTTP 200 |
| Config 설정 | http://localhost:8888/identity-service/dev | 설정 파일 목록(JSON) |

Gateway 경로는 API 명세서 v1.0 기준 `/api/v1/...`예요 (서비스별 경로는 루트 `README.md` 모듈 표).

combination 자체 상태는 컨테이너 내부에서 포트 8085의 `/actuator/health`로 확인해요. `docker compose --profile combination ps combination-service`에서 이 상태 점검의 결과(`healthy`)를 볼 수 있어요.
Config Server의 `/combination-service/dev` 응답에는 모델 설정이 있어야 해요. PostgreSQL과 Valkey 연결은 combination 컨테이너 안에서 `/actuator/health/readiness`를 호출해 확인해요.

gateway 응답 코드 읽는 법:

| 코드 | 뜻 |
|---|---|
| 400 | gateway가 막은 경로(`/internal`, `/actuator/health` 외의 `/actuator` 등)이거나, 서비스가 입력값을 거절함 |
| 401 | 로그인 토큰이 없거나 만료됨. 토큰 없이 되는 요청은 `POST /api/v1/auth/oauth/{provider}/login`과 `POST /api/v1/auth/token/refresh`뿐이에요 |
| 503 | gateway가 그 서비스를 Eureka에서 못 찾음 (안 띄웠거나, 막 띄워서 아직 목록에 없음), 또는 서비스에 연결하지 못함 (막 죽어서 Eureka 목록에만 남아 있음 등) |
| 404 | 서비스까지 갔지만 그 API가 없음, 또는 gateway에 그 경로 라우트가 없음 |
| 500 | 원인을 모르는 오류. gateway와 그 서비스의 로그를 확인해요 |

> Java 서비스를 막 띄우면 **30~60초 동안 503**이 나와요. Eureka와 gateway가 목록을 30초마다 새로 받기 때문이에요. 고장이 아니에요.

연결에 실패한 서버 주소를 봐야 하면 gateway 로그를 잠깐 자세히 켜고, 확인한 뒤 꺼요.

1. `stack.yml`의 `gateway` → `environment`에 `LOGGING_LEVEL_REACTOR_NETTY_TRANSPORT: DEBUG`를 넣고 `docker compose up -d gateway`로 다시 띄워요.
2. 같은 요청을 다시 보내고 `docker compose logs gateway | grep "Connect attempt"`로 주소를 봐요.
3. 넣은 줄을 지우고 `docker compose up -d gateway`를 한 번 더 실행해요.

호스트 이름을 못 찾은 경우(gateway 로그에 `UnknownHostException`)에는 주소가 나오지 않아요. combination이 그렇다면 컨테이너가 떠 있는지와 `COMBINATION_SERVICE_URI`를 확인해요.

## 4-1. 지표 화면 (Prometheus · Grafana, 선택)

평소 명령으로는 뜨지 않아요. 서비스별 요청 수, 응답 시간 p95, 5xx 오류율, JVM 메모리를 볼 때만 켜요.

```bash
docker compose --profile all --profile monitoring up -d --build
```

| 확인 | 주소 |
|---|---|
| 대시보드 | http://localhost:3000/d/yorijori-services (로그인 없음) |
| 지표를 모으는 상태 | http://localhost:9090/targets |

- 서비스가 Eureka에 등록된 뒤 1분쯤 지나야 그래프가 나와요. 요청이 없는 서비스는 비어 있어요.
- identity-service는 보안 설정이 `/actuator/health`만 열어 두어서 지금은 `401`로 나와요.
- combination-worker는 포트와 지표 주소가 없어서 화면에 나오지 않아요. 로그로 봐요.
- 실제 데이터로 취향 기반 간식·음료까지 보려면 preference-service가 상품 추천판을 받아야 해요. `.env`에 `PREFERENCE_HOME_APPROVED_DICTIONARY`(추천판의 `dictionaryVersion`), `PREFERENCE_DICTIONARY_DIR`(검수한 `attribute-dictionary.json`이 있는 레포 밖 폴더), `PREFERENCE_SNAPSHOT_DICTIONARY_SHA256`(그 파일의 해시), `PREFERENCE_SNAPSHOT_ENABLED=true`를 적어요. `PREFERENCE_HOME_APPROVED_SAFETY_METADATA`는 기본값이 catalog와 같아서 사전판이 바뀔 때만 고쳐요. 사전 버전이 비거나 다르면 취향 조회가 503이 되고, 메인 조합만 저장돼요.
- 모니터링만 끄기: `docker compose --profile monitoring rm -sf prometheus grafana`
- 전부 내릴 때는 `docker compose --profile all --profile monitoring down`이에요. `--profile monitoring`을 빼면 두 컨테이너가 남아요.
- 메모리는 Prometheus 256MB, Grafana 384MB까지만 써요. 설정과 대시보드 파일은 `infra/monitoring/`에 있고 AWS도 같은 파일을 써요.

## 5. 구성

| 서비스 | 포트 (Mac에서) | 스키마 · DB 계정 | 프로필 |
|---|---|---|---|
| gateway | 8080 | - | 공통 |
| eureka-server | 8761 | - | 공통 |
| config-server | 8888 | - | 공통 |
| postgres | 5432 | DB `yorijori` | 공통 |
| valkey | 6379 | - | 공통 |
| identity-service | (안 엶) | `identity` · `identity_svc` | identity |
| catalog-service | (안 엶) | `catalog` · `catalog_svc` | catalog |
| preference-service | (안 엶) | `preference` · `preference_svc` | preference |
| combination-service (Python) | (안 엶) | `combination` · `combination_svc` | combination |
| combination-worker (Python) | - | `combination` · `combination_svc` | combination |
| order-service | (안 엶) | `orders` · `orders_svc` | order |
| community-service | (안 엶) | `community` · `community_svc` | community |
| prometheus | 9090 | - | monitoring |
| grafana | 3000 | - | monitoring |

- PostgreSQL · Valkey 이미지 버전은 `versions.env`에 있어요.
- 포트는 모두 `127.0.0.1`에만 열려 있어서 같은 와이파이의 다른 기기는 접속하지 못해요.
- 업무 서비스는 Mac에 포트를 열지 않아요. 요청은 gateway(8080)로만 들어가요 (AWS에서 서비스가 비공개 서브넷에 있는 것과 같게).
- 각 DB 계정은 **자기 스키마만** 읽고 쓸 수 있어요. 다른 스키마는 `permission denied`.
- 시작 순서: postgres · valkey · config · eureka가 healthy → gateway · 업무 서비스. Config를 못 받으면 Java 서비스는 바로 멈춰요(fail-fast).
- Compose에서는 combination이 Config Server 응답을 받아야 기동해요. Eureka에 등록되지 않으면 백그라운드에서 재시도하고, Gateway의 Eureka 목록에 반영된 뒤 요청을 받을 수 있어요. 기본 `LLM_MODE=mock`이라 OpenAI 키 없이 떠요.
- combination-worker는 접수된 조합 생성 작업을 처리해요. 이 컨테이너가 없으면 작업이 계속 `RUNNING`이에요. 로컬은 가상 레시피와 상품을 쓰고(이때 취향 기반 간식·음료 추천은 꺼져 있어요), 실제 레시피를 쓰는 방법은 [generation-data.md](../../combination-service/docs/generation-data.md)에 있어요. 실제 데이터 없이 `.env`에 `GENERATION_SAMPLE_DATA=false`를 넣으면 접수가 503이 되고 이 컨테이너는 바로 종료돼요(정상). 먼저 `combination-service/migrations/apply.psql`을 적용해야 해요.

## 6. 파일

| 파일 | 역할 |
|---|---|
| `docker-compose.yml` | 실행 입구. `versions.env`와 `.env`를 읽어서 `stack.yml`에 넘김 |
| `stack.yml` | 서비스 정의 |
| `versions.env` | 이미지 버전 숫자는 여기 한 곳 (Java · Python · PostgreSQL · Valkey · Prometheus · Grafana). 배포(`deploy.yml`)도 이 파일을 읽어요 |
| `.env.example` → `.env` | 비밀값 이름 (값은 각자, 커밋 금지) |
| `scripts/init-env.sh` | `.env.example`로 `.env`를 만들고 DB · Valkey 비밀번호와 JWT 서명 키, 내부 API 공유 키, 검색 서명 키를 랜덤으로 채움 (이미 있으면 멈춤) |
| `db/init/01-schemas.sh` | DB를 **처음** 만들 때 스키마 6개 + 서비스 계정 생성, `pg_bigm` 설치 |

이미지를 만드는 Dockerfile은 배포와 테스트에도 쓰여서 이 폴더 밖 `docker/`에 있어요.

| 파일 (레포 맨 위 기준) | 역할 |
|---|---|
| `docker/java/Dockerfile` (+ `Dockerfile.dockerignore`) | Java 서비스 공통 이미지 (Gradle로 빌드 → JRE에서 실행) |
| `docker/postgres/Dockerfile` | 로컬 DB 이미지 (공식 postgres + `pg_bigm`). 배포에는 쓰지 않아요. AWS는 RDS가 확장을 제공해요 |
| `docker/python/Dockerfile` (+ `Dockerfile.dockerignore`) | combination 이미지 (빌드할 때 pytest도 돌림) |

Spring Boot · Spring Cloud 버전은 `gradle/libs.versions.toml`, Gradle 버전은 `gradle/wrapper/gradle-wrapper.properties`에 있어요.

## 7. 자주 막히는 것

| 증상 | 원인 · 해결 |
|---|---|
| `required variable ... is missing a value` | `.env`에 그 값이 비어 있어요 |
| `.env: no such file or directory` 또는 `env file .../.env not found` | `scripts/init-env.sh`를 안 했어요 |
| identity-service가 `exited (1)`, 로그에 `GOOGLE_CLIENT_ID가 필요합니다` | `.env`의 Google 값 두 개를 채워요 (2절) |
| 서비스가 `exited (1)`, 로그에 `password authentication failed` | `.env` 비밀번호를 DB를 만든 **뒤에** 바꿨어요. DB 계정은 처음 만들 때만 생겨요 → `docker compose --profile all down -v` 후 다시 띄우기 (로컬 데이터 지워짐) |
| 서비스가 `exited (1)`, 로그에 `ConfigClientFailFastException` | config-server가 안 떠 있거나 `CONFIG_REPO_DIR` 경로가 틀렸어요 |
| `port is already allocated` 또는 `address already in use` | 5432 · 6379 · 8080 · 8761 · 8888 중 하나를 이미 쓰고 있어요. 앞의 문구는 다른 Docker 컨테이너, 뒤의 문구는 내 컴퓨터의 프로그램이에요. 그쪽을 끄세요 |
| 계속 503 | 1분 기다려도 503이면 Eureka 대시보드의 등록 상태와 `docker compose --profile all ps -a` 결과를 확인 |
| 빌드가 느림 | 처음만 느려요. Gradle · pip 캐시가 남아서 다음부터는 빨라요 |

## 8. AWS에서는

| 로컬 | AWS |
|---|---|
| `.env` | Secrets Manager → ECS 태스크 `secrets` (환경변수 이름은 같음) |
| `postgres` 컨테이너 | RDS PostgreSQL |
| `valkey` 컨테이너 | ElastiCache Valkey |
| config 폴더(native) | Config Server가 git 레포를 직접 읽음 |
| `docker/java/Dockerfile` · `docker/python/Dockerfile` | 같은 파일로 빌드해서 ECR에 올림 (`.github/workflows/deploy.yml`) |
| `depends_on` 순서 | 없음. 아침 시작 스케줄이 순서를 지킴 |
