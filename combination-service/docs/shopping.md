# AI 장보기 서비스 연결

Gateway가 외부 X-User-Id를 제거하고 인증된 ID를 넣는 환경에서만 TRUST_GATEWAY=true를 설정한다. 서비스 포트는 Gateway 이외의 외부 접근을 차단한다. 기본값은 false이며 보호 경로는 401을 반환한다.

기존 로컬 구성은 COMBINATION_SERVICE_URI와 환경 변수로 서비스 주소 및 설정을 전달한다. Eureka 등록이나 Config Server 호출은 하지 않는다. /health는 프로세스를, /actuator/health/readiness는 PostgreSQL SELECT 1 및 Valkey PING을 확인한다. readiness 경로는 내부에서만 사용한다.
