-- 요리조리 로컬 PostgreSQL 18 초기 스키마 및 서비스별 최소 권한 계정 생성
-- 로컬 개발용 초기 계정 비밀번호입니다. 운영 환경은 AWS RDS와 Secrets Manager로 분리합니다.

CREATE ROLE identity_svc LOGIN PASSWORD 'identity_local_pw';
CREATE ROLE catalog_svc LOGIN PASSWORD 'catalog_local_pw';
CREATE ROLE preference_svc LOGIN PASSWORD 'preference_local_pw';
CREATE ROLE combination_svc LOGIN PASSWORD 'combination_local_pw';
CREATE ROLE orders_svc LOGIN PASSWORD 'orders_local_pw';
CREATE ROLE community_svc LOGIN PASSWORD 'community_local_pw';

REVOKE CREATE ON SCHEMA public FROM PUBLIC;

-- 1. identity-service (8081)
CREATE SCHEMA IF NOT EXISTS identity AUTHORIZATION identity_svc;
REVOKE ALL ON SCHEMA identity FROM PUBLIC;
GRANT ALL ON SCHEMA identity TO identity_svc;
ALTER ROLE identity_svc SET search_path TO identity;

-- 2. catalog-service (8082)
CREATE SCHEMA IF NOT EXISTS catalog AUTHORIZATION catalog_svc;
REVOKE ALL ON SCHEMA catalog FROM PUBLIC;
GRANT ALL ON SCHEMA catalog TO catalog_svc;
ALTER ROLE catalog_svc SET search_path TO catalog;

-- 3. preference-service (8084)
CREATE SCHEMA IF NOT EXISTS preference AUTHORIZATION preference_svc;
REVOKE ALL ON SCHEMA preference FROM PUBLIC;
GRANT ALL ON SCHEMA preference TO preference_svc;
ALTER ROLE preference_svc SET search_path TO preference;

-- 4. combination-service (8085, Python FastAPI 예약)
CREATE SCHEMA IF NOT EXISTS combination AUTHORIZATION combination_svc;
REVOKE ALL ON SCHEMA combination FROM PUBLIC;
GRANT ALL ON SCHEMA combination TO combination_svc;
ALTER ROLE combination_svc SET search_path TO combination;

-- 5. order-service (8086)
CREATE SCHEMA IF NOT EXISTS orders AUTHORIZATION orders_svc;
REVOKE ALL ON SCHEMA orders FROM PUBLIC;
GRANT ALL ON SCHEMA orders TO orders_svc;
ALTER ROLE orders_svc SET search_path TO orders;

-- 6. community-service (8087)
CREATE SCHEMA IF NOT EXISTS community AUTHORIZATION community_svc;
REVOKE ALL ON SCHEMA community FROM PUBLIC;
GRANT ALL ON SCHEMA community TO community_svc;
ALTER ROLE community_svc SET search_path TO community;
