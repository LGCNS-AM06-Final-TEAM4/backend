resource "aws_ecs_cluster" "main" {
  name = "${local.name_prefix}-cluster"

  setting {
    name  = "containerInsights"
    value = "disabled"
  }

  tags = {
    Name = "${local.name_prefix}-cluster"
  }
}

resource "aws_ecs_cluster_capacity_providers" "main" {
  cluster_name       = aws_ecs_cluster.main.name
  capacity_providers = ["FARGATE", "FARGATE_SPOT"]

  default_capacity_provider_strategy {
    capacity_provider = "FARGATE"
    weight            = 1
  }
}

resource "aws_cloudwatch_log_group" "services" {
  for_each = local.services

  name              = "/ecs/${local.name_prefix}/${each.key}"
  retention_in_days = 14

  tags = {
    Name    = "${local.name_prefix}-logs-${each.key}"
    Service = each.key
  }
}

data "aws_iam_policy_document" "ecs_task_assume_role" {
  statement {
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["ecs-tasks.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "ecs_task_execution" {
  name               = "${local.name_prefix}-ecs-execution-role"
  assume_role_policy = data.aws_iam_policy_document.ecs_task_assume_role.json
}

resource "aws_iam_role_policy_attachment" "ecs_task_execution" {
  role       = aws_iam_role.ecs_task_execution.name
  policy_arn = "arn:aws:iam::aws:policy/service-role/AmazonECSTaskExecutionRolePolicy"
}

resource "aws_iam_role_policy" "ecs_secrets_read" {
  name = "${local.name_prefix}-ecs-secrets-read"
  role = aws_iam_role.ecs_task_execution.id

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect = "Allow"
        Action = ["secretsmanager:GetSecretValue"]
        Resource = [
          aws_secretsmanager_secret.db_credentials.arn,
          aws_secretsmanager_secret.app_jwt.arn,
          aws_secretsmanager_secret.ai_api_keys.arn,
          aws_secretsmanager_secret.valkey_auth.arn,
        ]
      }
    ]
  })
}

resource "aws_iam_role" "ecs_task" {
  name               = "${local.name_prefix}-ecs-task-role"
  assume_role_policy = data.aws_iam_policy_document.ecs_task_assume_role.json
}

resource "aws_service_discovery_private_dns_namespace" "internal" {
  name        = local.service_namespace
  description = "Private DNS namespace for Yorijori internal MSA services"
  vpc         = aws_vpc.main.id
}

resource "aws_service_discovery_service" "services" {
  for_each = local.services

  name = each.key

  dns_config {
    namespace_id = aws_service_discovery_private_dns_namespace.internal.id

    dns_records {
      ttl  = 10
      type = "A"
    }

    routing_policy = "MULTIVALUE"
  }
}

resource "aws_lb" "internal" {
  name               = "${local.name_prefix}-internal-alb"
  internal           = true
  load_balancer_type = "application"
  security_groups    = [aws_security_group.alb.id]
  subnets            = aws_subnet.private[*].id

  tags = {
    Name = "${local.name_prefix}-internal-alb"
  }
}

resource "aws_lb_target_group" "gateway" {
  name        = "${local.name_prefix}-gateway-tg"
  port        = local.services["gateway"].port
  protocol    = "HTTP"
  target_type = "ip"
  vpc_id      = aws_vpc.main.id

  health_check {
    path                = local.services["gateway"].health_path
    healthy_threshold   = 2
    unhealthy_threshold = 3
    interval            = 30
    timeout             = 5
    matcher             = "200"
  }
}

resource "aws_lb_listener" "http" {
  load_balancer_arn = aws_lb.internal.arn
  port              = 80
  protocol          = "HTTP"

  default_action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.gateway.arn
  }
}

resource "aws_ecs_task_definition" "services" {
  for_each = local.services

  family                   = "${local.name_prefix}-${each.key}"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = tostring(each.value.cpu)
  memory                   = tostring(each.value.memory)
  execution_role_arn       = aws_iam_role.ecs_task_execution.arn
  task_role_arn            = aws_iam_role.ecs_task.arn

  container_definitions = jsonencode([
    {
      name      = each.key
      image     = "${aws_ecr_repository.services[each.key].repository_url}:${var.default_image_tag}"
      essential = true
      portMappings = [
        {
          containerPort = each.value.port
          hostPort      = each.value.port
          protocol      = "tcp"
        }
      ]
      environment = concat(
        [
          {
            name  = "SERVER_PORT"
            value = tostring(each.value.port)
          }
        ],
        each.value.uses_eureka ? [
          {
            name  = "CONFIG_SERVER_URI"
            value = "http://config-server.${local.service_namespace}:8888"
          },
          {
            name  = "EUREKA_URI"
            value = "http://eureka-server.${local.service_namespace}:8761/eureka"
          }
        ] : [],
        each.key == "gateway" ? [
          {
            name  = "COMBINATION_SERVICE_URI"
            value = "http://combination-service.${local.service_namespace}:8085"
          }
        ] : [],
        each.value.uses_db ? [
          {
            name  = "DB_HOST"
            value = aws_db_instance.postgres.address
          },
          {
            name  = "DB_PORT"
            value = "5432"
          },
          {
            name  = "DB_NAME"
            value = var.db_name
          },
          {
            name  = "DB_USERNAME"
            value = "${each.value.db_schema}_svc"
          }
        ] : [],
        each.value.uses_redis && each.value.runtime == "java" ? [
          {
            name  = "REDIS_HOST"
            value = aws_elasticache_replication_group.valkey.primary_endpoint_address
          },
          {
            name  = "REDIS_PORT"
            value = "6379"
          },
          {
            name  = "REDIS_SSL_ENABLED"
            value = "true"
          }
        ] : [],
        each.value.runtime == "python" ? [
          {
            name  = "DB_SCHEMA"
            value = each.value.db_schema
          },
          {
            name  = "REDIS_HOST"
            value = aws_elasticache_replication_group.valkey.primary_endpoint_address
          },
          {
            name  = "REDIS_PORT"
            value = "6379"
          },
          {
            name  = "REDIS_SSL"
            value = "true"
          },
          {
            name  = "LLM_MODE"
            value = var.llm_mode
          },
          {
            name  = "OPENAI_MODEL"
            value = var.openai_model
          },
          {
            name  = "CLOUDFLARE_IMAGE_MODEL"
            value = "@cf/black-forest-labs/flux-1-schnell"
          },
          {
            name  = "WHISPER_MODEL_SIZE"
            value = "medium"
          }
        ] : []
      )
      secrets = concat(
        each.value.uses_db ? [
          {
            name      = each.value.db_password_env
            valueFrom = "${aws_secretsmanager_secret.db_credentials.arn}:${each.value.db_password_key}::"
          }
        ] : [],
        each.value.uses_redis ? [
          {
            name      = "REDIS_PASSWORD"
            valueFrom = "${aws_secretsmanager_secret.valkey_auth.arn}:REDIS_PASSWORD::"
          }
        ] : [],
        each.value.uses_jwt ? [
          {
            name      = "JWT_SECRET"
            valueFrom = "${aws_secretsmanager_secret.app_jwt.arn}:JWT_SECRET::"
          }
        ] : [],
        each.key == "combination-service" ? [
          {
            name      = "OPENAI_API_KEY"
            valueFrom = "${aws_secretsmanager_secret.ai_api_keys.arn}:OPENAI_API_KEY::"
          },
          {
            name      = "CLOUDFLARE_ACCOUNT_ID"
            valueFrom = "${aws_secretsmanager_secret.ai_api_keys.arn}:CLOUDFLARE_ACCOUNT_ID::"
          },
          {
            name      = "CLOUDFLARE_API_TOKEN"
            valueFrom = "${aws_secretsmanager_secret.ai_api_keys.arn}:CLOUDFLARE_API_TOKEN::"
          }
        ] : []
      )
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          "awslogs-group"         = aws_cloudwatch_log_group.services[each.key].name
          "awslogs-region"        = var.aws_region
          "awslogs-stream-prefix" = "ecs"
        }
      }
    }
  ])

  tags = {
    Name    = "${local.name_prefix}-taskdef-${each.key}"
    Service = each.key
  }
}

resource "aws_ecs_service" "services" {
  for_each = local.services

  name            = each.key
  cluster         = aws_ecs_cluster.main.id
  task_definition = aws_ecs_task_definition.services[each.key].arn
  desired_count   = var.ecs_initial_desired_count
  launch_type     = "FARGATE"

  network_configuration {
    subnets          = aws_subnet.private[*].id
    security_groups  = [aws_security_group.ecs_tasks.id]
    assign_public_ip = false
  }

  service_registries {
    registry_arn = aws_service_discovery_service.services[each.key].arn
  }

  dynamic "load_balancer" {
    for_each = each.key == "gateway" ? [1] : []
    content {
      target_group_arn = aws_lb_target_group.gateway.arn
      container_name   = "gateway"
      container_port   = local.services["gateway"].port
    }
  }

  lifecycle {
    ignore_changes = [desired_count, task_definition]
  }

  depends_on = [aws_lb_listener.http]

  tags = {
    Name    = "${local.name_prefix}-svc-${each.key}"
    Service = each.key
  }
}
