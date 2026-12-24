# AI 작업 안내 (backend)

이 저장소에서 일하는 AI 도구가 먼저 읽는 문서예요. 자세한 내용은 링크한 문서를 따르고, 이 문서와 코드가 다르면 코드를 믿고 사용자에게 알려요.

## 1. pull한 뒤 로컬 맞추기

"내 로컬 설정 맞춰 줘"라는 요청을 받으면 이 순서로 해요. 명령은 저장소의 `infra/local` 폴더에서 bash나 zsh로 실행해요. Windows는 Git Bash나 WSL을 써요(PowerShell에서는 안 돼요).

**① `.env`가 없으면 만들기.** 이미 있으면 이 명령은 아무것도 바꾸지 않고 멈춰요.

```bash
scripts/init-env.sh
```

예전에 띄운 DB 데이터가 남아 있는데 `.env`만 새로 만들면 비밀번호가 달라 접속이 막혀요. 데이터를 지우는 `down -v`는 사용자에게 먼저 물어봐요.

**② `.env`가 있으면 빠졌거나 빈 키의 이름만 확인하기.** `.env`를 덮어쓰거나 지우지 않아요.

```bash
awk '
  /^[ \t]*(export[ \t]+)?[A-Z_]+[ \t]*[=:]/ {
    name = $0; sub(/^[ \t]*(export[ \t]+)?/, "", name); sub(/[ \t]*[=:].*/, "", name)
    value = $0; sub(/^[^=:]*[=:]/, "", value)
    if (FILENAME == ".env.example") names[++n] = name
    else filled[name] = (value !~ /^[ \t]*(("[ \t]*"|\047[ \t]*\047)[ \t]*(#.*)?)?[ \t\r]*$/)
  }
  END { for (i = 1; i <= n; i++) if (!filled[names[i]]) print names[i] }
' .env.example .env
```

- `INTERNAL_API_KEY`나 `SEARCH_TOKEN_KEY`가 나오면 ③으로 채워요.
- `*_PASSWORD`가 나오면 직접 채우지 말고 사용자에게 알려요. DB 비밀번호는 처음 만들 때 볼륨에 저장돼서, `.env`만 바꾸면 접속이 막혀요.
- `JWT_SECRET`, `GOOGLE_*`는 [infra/local/README.md](infra/local/README.md) 2절을 봐요.

**③ `INTERNAL_API_KEY`와 `SEARCH_TOKEN_KEY` 채우기.** 없거나 비어 있는 키만 채워요. 이미 값이 있으면 그대로 두고, 값은 화면에 나오지 않아요. ②와 ③은 Compose처럼 `export`나 `=` 앞뒤 공백이 있는 줄도 읽고, 같은 키가 여러 줄이면 마지막 줄을 봐요. 중복된 줄은 지우지 않아요.

```bash
for name in INTERNAL_API_KEY SEARCH_TOKEN_KEY; do
  key=$(openssl rand -hex 32) && [ ${#key} -eq 64 ] && (umask 077; NAME=$name KEY=$key awk '
    { line[NR] = $0 }
    $0 ~ "^[ \t]*(export[ \t]+)?" ENVIRON["NAME"] "[ \t]*[=:]" { last = NR }
    END {
      if (!last) line[last = NR + 1] = ENVIRON["NAME"] "="
      value = line[last]; sub(/^[^=:]*[=:]/, "", value)
      if (value ~ /^[ \t]*(("[ \t]*"|\047[ \t]*\047)[ \t]*(#.*)?)?[ \t\r]*$/) sub(/[=:].*/, "=" ENVIRON["KEY"], line[last])
      for (i = 1; i in line; i++) print line[i]
    }
  ' .env > .env.tmp && mv .env.tmp .env); rm -f .env.tmp; unset key
done
```

**④ 쓰던 업무 서비스만 다시 띄우기.** 아래에서 필요 없는 이름은 빼요. DB와 Valkey는 다시 만들지 않아요.

```bash
docker compose --profile all up -d --build identity-service catalog-service preference-service combination-service order-service community-service
```

`gateway`, `eureka-server`, `config-server`, `common`, `infra/local`도 바뀌었으면 서비스 이름을 빼고 `docker compose --profile all up -d --build`로 띄워요. 확인 방법과 자주 막히는 것은 [infra/local/README.md](infra/local/README.md) 4절과 7절에 있어요.

## 2. 지금 규칙

- **입구**: 밖에서는 gateway(`localhost:8080`)로만 들어가요. compose는 업무 서비스의 포트를 열지 않아요. 서비스별 포트와 경로는 [README.md](README.md)의 모듈 표를 봐요.
- **Swagger**: 화면은 `http://localhost:8080/swagger-ui.html` 한 곳이에요. `.env`에 `SWAGGER_ENABLED=true`를 넣었을 때만 열려요.
- **회원 ID**: gateway가 토큰을 확인하고 `X-User-Id`를 넣어요. 밖에서 온 `X-User-Id`는 gateway가 지워요. 서비스에서 토큰을 다시 풀지 않아요.
- **내부 API**: `/internal/**`는 gateway가 막아요. 서비스끼리는 `X-Internal-Key` 헤더에 `INTERNAL_API_KEY` 값을 넣어 불러요.
- **이벤트**: 새로 만드는 발행과 구독은 `common-event` 모듈을 써요. 스트림과 eventType 이름은 새로 짓지 말고 [common-event/README.md](common-event/README.md) 6절과 각 서비스 `application.yml`을 봐요. 둘이 다르거나 아직 정하지 않은 이름이면 사용자에게 물어봐요.
- **AWS 내부 주소**: eureka와 config는 `platform.yorijori.internal`, combination은 `combination.yorijori.internal`이에요. 포트는 [infra/aws/README.md](infra/aws/README.md)에 있어요.
- **버전**: 이미지 버전(Java, Python, PostgreSQL, Valkey)은 `infra/local/versions.env`만 기준이에요. 여기서 다루지 않는 Spring과 Gradle 버전의 위치는 그 파일의 주석에 있어요.

## 3. 하지 말 것

- 비밀값을 커밋하거나 출력하지 않아요. `.env`를 통째로 읽지 않고, 값이 그대로 나오는 `docker compose config`도 `-q` 없이 실행하지 않아요.
- 다른 서비스의 DB 스키마를 읽거나 쓰지 않아요. 필요한 값은 API나 이벤트로 받아요.
- 서비스마다 Swagger 화면을 따로 만들지 않아요.
- AWS 리소스를 콘솔이나 CLI로 직접 바꾸지 않아요. Terraform 코드로만 고치고, `apply`와 `destroy`는 실행하지 않아요.
- 사용자에게 확인받지 않고 push하거나 병합하지 않아요.

## 4. 작업을 올릴 때

브랜치, 커밋, PR 형식은 [docs/협업규칙.md](docs/협업규칙.md)를 따라요. 빌드와 테스트 명령은 [docs/개발환경.md](docs/개발환경.md) 5~7절에 있어요. 실행하지 못한 확인은 했다고 쓰지 않아요.
