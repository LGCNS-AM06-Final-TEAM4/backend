resource "aws_db_subnet_group" "main" {
  name       = "${local.name_prefix}-db-subnet-group"
  subnet_ids = aws_subnet.private[*].id

  tags = {
    Name = "${local.name_prefix}-db-subnet-group"
  }
}

resource "aws_db_instance" "postgres" {
  identifier                  = "${local.name_prefix}-postgres"
  engine                      = "postgres"
  engine_version              = var.db_engine_version
  instance_class              = var.db_instance_class
  allocated_storage           = 20
  max_allocated_storage       = 50
  storage_type                = "gp3"
  storage_encrypted           = true
  db_name                     = var.db_name
  username                    = var.db_master_username
  manage_master_user_password = true
  port                        = 5432
  db_subnet_group_name        = aws_db_subnet_group.main.name
  vpc_security_group_ids      = [aws_security_group.database.id]
  publicly_accessible         = false
  multi_az                    = false
  backup_retention_period     = var.rds_backup_retention_period
  skip_final_snapshot         = var.rds_skip_final_snapshot
  final_snapshot_identifier   = "${local.name_prefix}-postgres-final"
  deletion_protection         = var.rds_deletion_protection

  tags = {
    Name = "${local.name_prefix}-postgres"
  }
}

resource "aws_elasticache_subnet_group" "main" {
  name       = "${local.name_prefix}-valkey-subnet-group"
  subnet_ids = aws_subnet.private[*].id
}

resource "random_password" "valkey_auth" {
  length  = 32
  special = false
}

resource "aws_elasticache_replication_group" "valkey" {
  replication_group_id       = "${local.name_prefix}-valkey"
  description                = "Yorijori Valkey 8 cache and Redis Streams"
  engine                     = "valkey"
  engine_version             = var.valkey_engine_version
  node_type                  = var.valkey_node_type
  num_cache_clusters         = 1
  port                       = 6379
  subnet_group_name          = aws_elasticache_subnet_group.main.name
  security_group_ids         = [aws_security_group.database.id]
  at_rest_encryption_enabled = true
  transit_encryption_enabled = true
  auth_token                 = random_password.valkey_auth.result

  tags = {
    Name = "${local.name_prefix}-valkey"
  }
}

resource "aws_secretsmanager_secret" "db_credentials" {
  name                    = "${var.project_name}/${var.environment}/db-service-credentials"
  description             = "Service-scoped PostgreSQL passwords for 6 Yorijori schemas"
  recovery_window_in_days = 7

  tags = {
    Name = "${local.name_prefix}-secret-db-credentials"
  }
}

resource "aws_secretsmanager_secret" "app_jwt" {
  name                    = "${var.project_name}/${var.environment}/jwt-signing"
  description             = "JWT signing key shared by gateway and identity-service"
  recovery_window_in_days = 7

  tags = {
    Name = "${local.name_prefix}-secret-app-jwt"
  }
}

resource "aws_secretsmanager_secret" "ai_api_keys" {
  name                    = "${var.project_name}/${var.environment}/ai-api-keys"
  description             = "External AI API keys (OpenAI and Cloudflare Workers AI)"
  recovery_window_in_days = 7

  tags = {
    Name = "${local.name_prefix}-secret-ai-api-keys"
  }
}

resource "aws_secretsmanager_secret" "valkey_auth" {
  name                    = "${var.project_name}/${var.environment}/valkey-auth"
  description             = "ElastiCache Valkey 8 AUTH token managed by Terraform"
  recovery_window_in_days = 7

  tags = {
    Name = "${local.name_prefix}-secret-valkey-auth"
  }
}

resource "aws_secretsmanager_secret_version" "valkey_auth" {
  secret_id = aws_secretsmanager_secret.valkey_auth.id
  secret_string = jsonencode({
    REDIS_PASSWORD = random_password.valkey_auth.result
  })
}
