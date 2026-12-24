# AI 장보기 서비스 연결

Gateway가 외부 X-User-Id를 제거하고 인증된 ID를 넣는 환경에서만 TRUST_GATEWAY=true를 설정한다. 서비스 포트는 Gateway 이외의 외부 접근을 차단한다. 기본값은 false이며 보호 경로는 401을 반환한다.

기존 로컬 구성은 COMBINATION_SERVICE_URI와 환경 변수로 서비스 주소 및 설정을 전달한다. Eureka 등록이나 Config Server 호출은 하지 않는다. /health는 프로세스를, /actuator/health/readiness는 PostgreSQL SELECT 1 및 Valkey PING을 확인한다. readiness 경로는 내부에서만 사용한다.

## 배포 전 DB 준비

배포 담당자가 서비스 시작 전 저장소의 combination-service 디렉터리에서 combination 스키마 소유자 권한으로 실행한다. PostgreSQL 접속은 PGHOST, PGDATABASE, PGUSER 및 기존 인증 설정을 사용한다.

    psql -X -f migrations/apply.psql

애플리케이션 기동 시 DDL을 실행하지 않는다. 위 명령은 같은 DB의 동시 실행을 직렬화하고 테이블이 없는 단계만 001 → 002 → 003 순으로 실행한다. 실패 시 배포를 중단하고 원인을 해결한 뒤 재실행한다. 기존 테이블의 컬럼 변경이나 불일치는 별도 마이그레이션이 필요하다. 서비스 계정에 요청·명령 테이블 읽기/쓰기와 ai_call_log INSERT 권한을 부여한다.

## 연동 설정

HOUSEHOLD_READ_URL, HOUSEHOLD_WRITE_URL에 {userId}를 포함한 내부 URL을 설정하고 INTERNAL_API_KEY를 주입한다. 저장 시 headcount, 해제 시 useOnboardingDefault=true와 함께 If-Preference-Profile-Version 및 Idempotency-Key를 전달한다. 연동 설정과 기존 기본값이 모두 없는 경우 미체크 확정은 로컬에서만 처리한다.

live 조건 추출의 ai_call_log에는 요청 ID, 모델, 토큰, 지연(ms), 예상 USD 비용, 상태만 남긴다. 모델에 맞게 EXTRACT_INPUT_USD_PER_MILLION 및 EXTRACT_OUTPUT_USD_PER_MILLION을 설정한다. 단가 또는 사용량이 없으면 비용은 NULL이다. 캐시 할인은 반영하지 않는다.

조회는 응답 본문의 onboarding.answers.householdSize와 응답 헤더 Preference-Profile-Version을 사용한다. 저장 성공 시 새 버전도 같은 응답 헤더로 확인한다. 두 요청에 X-Internal-Key가 필요하다. 인원 변경만으로는 기존 기본값을 해제하지 않는다. 해제하려면 confirm=true, saveHeadcountAsDefault=false를 명시한다.

로컬 compose는 Gateway가 외부 사용자 헤더를 제거하고 인증된 ID를 전달하는 내부 네트워크에서만 TRUST_GATEWAY를 활성화한다. 음성 인식은 STT_ENABLED=true로 별도 활성화한다.
