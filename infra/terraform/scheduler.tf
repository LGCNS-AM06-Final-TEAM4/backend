data "aws_iam_policy_document" "scheduler_assume_role" {
  statement {
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["scheduler.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "scheduler" {
  name               = "${local.name_prefix}-workhours-scheduler-role"
  assume_role_policy = data.aws_iam_policy_document.scheduler_assume_role.json
}

resource "aws_iam_role_policy" "scheduler" {
  name = "${local.name_prefix}-workhours-scheduler-policy"
  role = aws_iam_role.scheduler.id

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect   = "Allow"
        Action   = ["ec2:StartInstances", "ec2:StopInstances"]
        Resource = aws_instance.nat.arn
      },
      {
        Effect   = "Allow"
        Action   = ["rds:StartDBInstance", "rds:StopDBInstance"]
        Resource = aws_db_instance.postgres.arn
      },
      {
        Effect   = "Allow"
        Action   = ["ecs:UpdateService"]
        Resource = values(aws_ecs_service.services)[*].id
      }
    ]
  })
}

resource "aws_scheduler_schedule_group" "workhours" {
  name = "${local.name_prefix}-workhours"
}

resource "aws_scheduler_schedule" "nat_start" {
  name                         = "${local.name_prefix}-nat-start"
  group_name                   = aws_scheduler_schedule_group.workhours.name
  schedule_expression          = var.infra_start_cron
  schedule_expression_timezone = var.schedule_timezone

  flexible_time_window {
    mode = "OFF"
  }

  target {
    arn      = "arn:aws:scheduler:::aws-sdk:ec2:startInstances"
    role_arn = aws_iam_role.scheduler.arn
    input = jsonencode({
      InstanceIds = [aws_instance.nat.id]
    })
  }
}

resource "aws_scheduler_schedule" "nat_stop" {
  name                         = "${local.name_prefix}-nat-stop"
  group_name                   = aws_scheduler_schedule_group.workhours.name
  schedule_expression          = var.weekday_stop_cron
  schedule_expression_timezone = var.schedule_timezone

  flexible_time_window {
    mode = "OFF"
  }

  target {
    arn      = "arn:aws:scheduler:::aws-sdk:ec2:stopInstances"
    role_arn = aws_iam_role.scheduler.arn
    input = jsonencode({
      InstanceIds = [aws_instance.nat.id]
    })
  }
}

resource "aws_scheduler_schedule" "rds_start" {
  name                         = "${local.name_prefix}-rds-start"
  group_name                   = aws_scheduler_schedule_group.workhours.name
  schedule_expression          = var.infra_start_cron
  schedule_expression_timezone = var.schedule_timezone

  flexible_time_window {
    mode = "OFF"
  }

  target {
    arn      = "arn:aws:scheduler:::aws-sdk:rds:startDBInstance"
    role_arn = aws_iam_role.scheduler.arn
    input = jsonencode({
      DbInstanceIdentifier = aws_db_instance.postgres.identifier
    })
  }
}

resource "aws_scheduler_schedule" "rds_stop" {
  name                         = "${local.name_prefix}-rds-stop"
  group_name                   = aws_scheduler_schedule_group.workhours.name
  schedule_expression          = var.weekday_stop_cron
  schedule_expression_timezone = var.schedule_timezone

  flexible_time_window {
    mode = "OFF"
  }

  target {
    arn      = "arn:aws:scheduler:::aws-sdk:rds:stopDBInstance"
    role_arn = aws_iam_role.scheduler.arn
    input = jsonencode({
      DbInstanceIdentifier = aws_db_instance.postgres.identifier
    })
  }
}

resource "aws_scheduler_schedule" "ecs_scale_up" {
  for_each = var.ecs_scheduled_services

  name                         = "${local.name_prefix}-ecs-up-${each.key}"
  group_name                   = aws_scheduler_schedule_group.workhours.name
  schedule_expression          = var.weekday_start_cron
  schedule_expression_timezone = var.schedule_timezone

  flexible_time_window {
    mode = "OFF"
  }

  target {
    arn      = "arn:aws:scheduler:::aws-sdk:ecs:updateService"
    role_arn = aws_iam_role.scheduler.arn
    input = jsonencode({
      Cluster      = aws_ecs_cluster.main.name
      Service      = aws_ecs_service.services[each.key].name
      DesiredCount = 1
    })
  }
}

resource "aws_scheduler_schedule" "ecs_scale_down" {
  for_each = var.ecs_scheduled_services

  name                         = "${local.name_prefix}-ecs-down-${each.key}"
  group_name                   = aws_scheduler_schedule_group.workhours.name
  schedule_expression          = var.weekday_stop_cron
  schedule_expression_timezone = var.schedule_timezone

  flexible_time_window {
    mode = "OFF"
  }

  target {
    arn      = "arn:aws:scheduler:::aws-sdk:ecs:updateService"
    role_arn = aws_iam_role.scheduler.arn
    input = jsonencode({
      Cluster      = aws_ecs_cluster.main.name
      Service      = aws_ecs_service.services[each.key].name
      DesiredCount = 0
    })
  }
}
