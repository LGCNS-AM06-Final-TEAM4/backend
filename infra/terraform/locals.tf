locals {
  name_prefix       = "${var.project_name}-${var.environment}"
  service_namespace = "${var.project_name}.local"

  common_tags = {
    Project     = var.project_name
    Environment = var.environment
    ManagedBy   = "terraform"
  }

  public_subnet_cidrs = [
    cidrsubnet(var.vpc_cidr, 8, 1),
    cidrsubnet(var.vpc_cidr, 8, 2),
  ]

  private_subnet_cidrs = [
    cidrsubnet(var.vpc_cidr, 8, 11),
    cidrsubnet(var.vpc_cidr, 8, 12),
  ]

  services = {
    config-server = {
      port            = 8888
      health_path     = "/actuator/health"
      cpu             = 256
      memory          = 512
      runtime         = "java"
      uses_db         = false
      db_schema       = ""
      db_password_env = ""
      db_password_key = ""
      uses_redis      = false
      uses_eureka     = false
      uses_jwt        = false
    }
    eureka-server = {
      port            = 8761
      health_path     = "/actuator/health"
      cpu             = 256
      memory          = 512
      runtime         = "java"
      uses_db         = false
      db_schema       = ""
      db_password_env = ""
      db_password_key = ""
      uses_redis      = false
      uses_eureka     = false
      uses_jwt        = false
    }
    gateway = {
      port            = 8080
      health_path     = "/actuator/health"
      cpu             = 512
      memory          = 1024
      runtime         = "java"
      uses_db         = false
      db_schema       = ""
      db_password_env = ""
      db_password_key = ""
      uses_redis      = false
      uses_eureka     = true
      uses_jwt        = true
    }
    identity-service = {
      port            = 8081
      health_path     = "/actuator/health"
      cpu             = 256
      memory          = 512
      runtime         = "java"
      uses_db         = true
      db_schema       = "identity"
      db_password_env = "IDENTITY_DB_PASSWORD"
      db_password_key = "identity_db_password"
      uses_redis      = true
      uses_eureka     = true
      uses_jwt        = true
    }
    catalog-service = {
      port            = 8082
      health_path     = "/actuator/health"
      cpu             = 256
      memory          = 512
      runtime         = "java"
      uses_db         = true
      db_schema       = "catalog"
      db_password_env = "CATALOG_DB_PASSWORD"
      db_password_key = "catalog_db_password"
      uses_redis      = true
      uses_eureka     = true
      uses_jwt        = false
    }
    preference-service = {
      port            = 8084
      health_path     = "/actuator/health"
      cpu             = 256
      memory          = 512
      runtime         = "java"
      uses_db         = true
      db_schema       = "preference"
      db_password_env = "PREFERENCE_DB_PASSWORD"
      db_password_key = "preference_db_password"
      uses_redis      = true
      uses_eureka     = true
      uses_jwt        = false
    }
    combination-service = {
      port            = 8085
      health_path     = "/health"
      cpu             = 512
      memory          = 1024
      runtime         = "python"
      uses_db         = true
      db_schema       = "combination"
      db_password_env = "DB_PASSWORD"
      db_password_key = "combination_db_password"
      uses_redis      = true
      uses_eureka     = false
      uses_jwt        = false
    }
    order-service = {
      port            = 8086
      health_path     = "/actuator/health"
      cpu             = 256
      memory          = 512
      runtime         = "java"
      uses_db         = true
      db_schema       = "orders"
      db_password_env = "ORDERS_DB_PASSWORD"
      db_password_key = "orders_db_password"
      uses_redis      = true
      uses_eureka     = true
      uses_jwt        = false
    }
    community-service = {
      port            = 8087
      health_path     = "/actuator/health"
      cpu             = 256
      memory          = 512
      runtime         = "java"
      uses_db         = true
      db_schema       = "community"
      db_password_env = "COMMUNITY_DB_PASSWORD"
      db_password_key = "community_db_password"
      uses_redis      = true
      uses_eureka     = true
      uses_jwt        = false
    }
  }
}
