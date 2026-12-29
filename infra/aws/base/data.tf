# ②단계: 데이터 (클라우드 사용신청서 v2.11)
#   RDS PostgreSQL 18 · db.t4g.small · Single-AZ · 20GB · 스키마 6개   → 평일 09~18시만 켬 (scheduler.tf)
#   ElastiCache Valkey 8 · cache.t4g.micro · 1노드 · 캐시 + Streams   → 상시
# var.data_stage_enabled = true 일 때만 만든다 (요금이 시작되는 단계라 ①단계와 나눠 켠다).
# 둘 다 Private Data 서브넷에만 두고, 보안 그룹으로 ECS 태스크에서만 접속하게 한다.

# ---------- RDS PostgreSQL ----------
resource "aws_db_subnet_group" "main" {
  count = var.data_stage_enabled ? 1 : 0

  name       = "${var.name}-db"
  subnet_ids = aws_subnet.data[*].id
  tags       = { Name = "${var.name}-db", Service = "rds" }
}

# 기본 그룹(default.postgres18)은 고칠 수 없어서 따로 만든다. 요금은 없다
# 이 그룹을 붙이거나 값을 바꿔도 RDS가 저절로 재시작하지 않는다. 재시작해야 적용된다
resource "aws_db_parameter_group" "main" {
  count = var.data_stage_enabled ? 1 : 0

  name        = "${var.name}-postgres18"
  family      = "postgres18"
  description = "PostgreSQL 18 defaults plus pg_bigm"

  # 피드 검색 색인용 pg_bigm을 미리 불러온다. 이 값은 기본값을 덮어쓰므로 default.postgres18에 있던 pg_stat_statements와 pg_tle도 함께 적는다 (2026-12-29 확인)
  parameter {
    name         = "shared_preload_libraries"
    value        = "pg_stat_statements,pg_tle,pg_bigm"
    apply_method = "pending-reboot"
  }

  tags = { Name = "${var.name}-postgres18", Service = "rds" }
}

resource "aws_db_instance" "main" {
  count = var.data_stage_enabled ? 1 : 0

  identifier     = "${var.name}-postgres"
  engine         = "postgres"
  engine_version = var.postgres_engine_version
  instance_class = var.db_instance_class

  allocated_storage = var.db_allocated_storage
  storage_type      = "gp3"
  storage_encrypted = true
  # 저장 공간 자동 증가는 끈다 (사용신청서 20GB 고정, 비용이 늘지 않게)

  db_name  = "yorijori" # 로컬 compose와 같은 DB 이름. 스키마 6개는 이 안에 만든다
  username = "postgres"
  # 관리자 비밀번호는 RDS가 직접 만들어 Secrets Manager에 보관한다 (10번째 비밀).
  # Terraform · tfstate · 사람 누구도 값을 몰라도 된다
  manage_master_user_password = true

  db_subnet_group_name   = aws_db_subnet_group.main[0].name
  vpc_security_group_ids = [aws_security_group.rds.id]
  publicly_accessible    = false
  parameter_group_name   = aws_db_parameter_group.main[0].name
  multi_az               = false # 사용신청서: Single-AZ

  # 밤에는 꺼져 있으니 백업 · 점검은 켜져 있는 시간의 끝(한국 17시대)에 잡는다. 시간은 UTC로 적는다.
  # 점검은 최종 발표일(2027-01-27, 수)을 피해 금요일로 둔다
  backup_retention_period = 1                     # 자동 백업 1일 (DB 크기만큼은 무료)
  backup_window           = "08:00-08:30"         # 한국 매일 17:00~17:30
  maintenance_window      = "fri:08:30-fri:09:00" # 한국 금요일 17:30~18:00
  copy_tags_to_snapshot   = true

  # 마이너 버전은 로컬 이미지와 맞춰 두려고 자동으로 올리지 않는다
  auto_minor_version_upgrade = false

  # 유료 부가 기능은 쓰지 않는다
  performance_insights_enabled = false
  monitoring_interval          = 0

  # 실수로 지우지 않게. 지울 때는 마지막 스냅샷을 남긴다
  deletion_protection       = var.rds_deletion_protection
  skip_final_snapshot       = false
  final_snapshot_identifier = "${var.name}-postgres-final"

  apply_immediately = true

  tags = { Name = "${var.name}-postgres", Service = "rds" }
}

# ---------- ElastiCache Valkey ----------
resource "aws_elasticache_subnet_group" "main" {
  count = var.data_stage_enabled ? 1 : 0

  name       = "${var.name}-cache"
  subnet_ids = aws_subnet.data[*].id
  tags       = { Name = "${var.name}-cache", Service = "elasticache" }
}

resource "aws_elasticache_replication_group" "main" {
  count = var.data_stage_enabled ? 1 : 0

  replication_group_id = "${var.name}-valkey"
  description          = "yorijori cache + Redis Streams"

  engine               = "valkey"
  engine_version       = var.valkey_engine_version
  parameter_group_name = "default.valkey8" # 기본값: maxmemory-policy volatile-lru (TTL 있는 캐시 키만 지움, 스트림은 안 지움)
  node_type            = var.cache_node_type
  port                 = 6379

  num_cache_clusters         = 1 # 사용신청서: 1노드 (복제본 없음)
  automatic_failover_enabled = false
  multi_az_enabled           = false

  subnet_group_name  = aws_elasticache_subnet_group.main[0].name
  security_group_ids = [aws_security_group.cache.id]

  # 비밀번호(AUTH)는 전송 암호화(TLS)가 켜져 있어야 쓸 수 있다.
  # 운영 서비스는 REDIS_SSL_ENABLED=true로 연결해야 한다 (로컬은 TLS 없음)
  at_rest_encryption_enabled = true
  transit_encryption_enabled = true
  transit_encryption_mode    = "required"
  auth_token_wo              = ephemeral.aws_secretsmanager_random_password.redis[0].random_password
  auth_token_wo_version      = var.secret_generation

  snapshot_retention_limit = 0                     # 스냅샷 안 함 (원본은 항상 PostgreSQL에 있고, 여기에는 캐시와 스트림만 둔다)
  maintenance_window       = "sun:18:00-sun:19:00" # 한국 월요일 03:00~04:00 (상시 가동이라 새벽에)

  apply_immediately = true

  tags = { Name = "${var.name}-valkey", Service = "elasticache" }
}
