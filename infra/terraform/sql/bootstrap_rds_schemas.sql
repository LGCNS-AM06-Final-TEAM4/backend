-- 요리조리 운영 AWS RDS PostgreSQL 18 초기 스키마 및 서비스별 최소 권한 계정 부트스트랩 스크립트
-- 실행 주체: RDS 마스터 계정 (yorijori_admin, rds_superuser)으로 1회 실행
-- 로컬 docker/postgres/init.sql과 동일한 6개 스키마/계정 권한 모델을 따릅니다.
-- 주의: 실행 전 아래 6개의 CHANGE_ME_STRONG_PW_* 플레이스홀더를 Secrets Manager(db-service-credentials)에
--       등록한 실제 강력 비밀번호와 동일하게 치환하세요. 실제 비밀번호는 절대 커밋하지 마세요.

DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'identity_svc') THEN
    CREATE ROLE identity_svc LOGIN PASSWORD 'CHANGE_ME_STRONG_PW_IDENTITY';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'catalog_svc') THEN
    CREATE ROLE catalog_svc LOGIN PASSWORD 'CHANGE_ME_STRONG_PW_CATALOG';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'preference_svc') THEN
    CREATE ROLE preference_svc LOGIN PASSWORD 'CHANGE_ME_STRONG_PW_PREFERENCE';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'combination_svc') THEN
    CREATE ROLE combination_svc LOGIN PASSWORD 'CHANGE_ME_STRONG_PW_COMBINATION';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orders_svc') THEN
    CREATE ROLE orders_svc LOGIN PASSWORD 'CHANGE_ME_STRONG_PW_ORDERS';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'community_svc') THEN
    CREATE ROLE community_svc LOGIN PASSWORD 'CHANGE_ME_STRONG_PW_COMMUNITY';
  END IF;
END
$$;

-- AWS RDS rds_superuser는 스키마 소유자(AUTHORIZATION) 지정 전 대상 역할 멤버십이 필요합니다.
GRANT identity_svc, catalog_svc, preference_svc, combination_svc, orders_svc, community_svc TO CURRENT_USER;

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

-- 4. combination-service (8085, Python FastAPI)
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
