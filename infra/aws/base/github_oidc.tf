# GitHub Actions → AWS: 액세스 키 없이 OIDC 역할로만 접근한다. 액세스 키를 만들거나 GitHub Secrets에 넣지 않는다
# GitHub가 "이 워크플로는 이 레포 · 이 브랜치에서 돌고 있다"는 토큰을 주면, AWS가 그걸 보고 역할을 빌려준다.

resource "aws_iam_openid_connect_provider" "github" {
  url            = "https://token.actions.githubusercontent.com"
  client_id_list = ["sts.amazonaws.com"]
  tags           = { Service = "cicd" }
}

data "aws_iam_policy_document" "github_trust" {
  statement {
    actions = ["sts:AssumeRoleWithWebIdentity"]

    principals {
      type        = "Federated"
      identifiers = [aws_iam_openid_connect_provider.github.arn]
    }

    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:aud"
      values   = ["sts.amazonaws.com"]
    }

    # 우리 backend 레포의 배포 브랜치(main)에서 돈 워크플로만.
    # 이 레포는 이름 뒤에 바뀌지 않는 ID가 붙는 형식을 쓴다 (use_immutable_subject = true). 확인:
    #   gh api repos/<조직>/<레포>/actions/oidc/customization/sub
    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:sub"
      values   = [for b in var.deploy_branches : "repo:${var.github_org}@${var.github_org_id}/${var.github_repo}@${var.github_repo_id}:ref:refs/heads/${b}"]
    }
  }
}

resource "aws_iam_role" "github_deploy" {
  name                 = "${var.name}-github-deploy"
  description          = "GitHub Actions (backend main) deploy role"
  assume_role_policy   = data.aws_iam_policy_document.github_trust.json
  max_session_duration = 3600
  tags                 = { Service = "cicd" }
}

# ①단계 권한: ECR에 이미지 올리기. ③단계 권한(ECS 배포 · 켜고 끄기)은 아래 github_ecs_deploy
data "aws_iam_policy_document" "github_ecr_push" {
  statement {
    sid       = "EcrLogin"
    actions   = ["ecr:GetAuthorizationToken"]
    resources = ["*"] # 이 API는 리소스를 지정할 수 없음
  }

  statement {
    sid = "EcrPush"
    actions = [
      "ecr:BatchCheckLayerAvailability",
      "ecr:BatchGetImage",
      "ecr:CompleteLayerUpload",
      "ecr:DescribeImages",
      "ecr:DescribeRepositories",
      "ecr:GetDownloadUrlForLayer", # Docker 29에서 이 권한 없이 push가 403으로 막혔다는 보고가 있어 넣는다 (actions/runner-images#13474)
      "ecr:InitiateLayerUpload",
      "ecr:PutImage",
      "ecr:UploadLayerPart",
    ]
    resources = [for r in aws_ecr_repository.service : r.arn]
  }
}

resource "aws_iam_role_policy" "github_ecr_push" {
  name   = "ecr-push"
  role   = aws_iam_role.github_deploy.id
  policy = data.aws_iam_policy_document.github_ecr_push.json
}

# ③단계 권한: ECS 배포(deploy.yml) · 아침 저녁 켜고 끄기. 같은 역할(backend main 브랜치만)에 최소로 더한다
#   deploy.yml: describe-task-definition → register-task-definition → update-service --task-definition
#   켜고 끄기  : update-service --desired-count (morning-up.yml · night-down.yml. 조회 권한은 아래 github_ecs_on_off)
data "aws_iam_policy_document" "github_ecs_deploy" {
  count = var.run_stage_enabled ? 1 : 0

  # 이 두 API는 리소스를 지정할 수 없다 (태스크 정의 패밀리 단위 제한 없음)
  statement {
    sid       = "EcsTaskDefinitions"
    actions   = ["ecs:DescribeTaskDefinition", "ecs:RegisterTaskDefinition"]
    resources = ["*"]
  }

  # 우리 클러스터의 서비스만
  statement {
    sid       = "EcsServices"
    actions   = ["ecs:DescribeServices", "ecs:UpdateService"]
    resources = [for s in aws_ecs_service.service : s.id]
  }

  # 새 태스크 정의에 기존 실행 역할 · 태스크 역할을 그대로 넘기려면 필요. ECS 태스크에만 넘길 수 있다
  statement {
    sid     = "PassEcsRoles"
    actions = ["iam:PassRole"]
    resources = concat(
      [for r in aws_iam_role.ecs_execution : r.arn],
      aws_iam_role.combination_task[*].arn,
      aws_iam_role.community_task[*].arn,
      aws_iam_role.identity_task[*].arn,
      aws_iam_role.preference_task[*].arn,
    )

    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = ["ecs-tasks.amazonaws.com"]
    }
  }
}

resource "aws_iam_role_policy" "github_ecs_deploy" {
  count = var.run_stage_enabled ? 1 : 0

  name   = "ecs-deploy"
  role   = aws_iam_role.github_deploy.id
  policy = data.aws_iam_policy_document.github_ecs_deploy[0].json
}

# ③단계 권한: 아침 저녁 켜고 끄기(.github/scripts/ecs-on-off.sh)에 더 필요한 조회 4개. 바꾸는 권한은 없다
data "aws_iam_policy_document" "github_ecs_on_off" {
  count = var.run_stage_enabled ? 1 : 0

  # 태스크가 HEALTHY인지, 끈 뒤 남은 태스크가 없는지. 우리 클러스터만
  # ListTasks는 태스크 단위로 제한할 수 없어 클러스터 조건으로 막는다
  statement {
    sid       = "EcsReadTasks"
    actions   = ["ecs:ListTasks", "ecs:DescribeTasks"]
    resources = ["*"]

    condition {
      test     = "ArnEquals"
      variable = "ecs:cluster"
      values   = [aws_ecs_cluster.main[0].arn]
    }
  }

  # RDS가 available인지
  statement {
    sid       = "RdsReadStatus"
    actions   = ["rds:DescribeDBInstances"]
    resources = [aws_db_instance.main[0].arn]
  }

  # NAT 인스턴스가 running인지. 이 API는 리소스를 지정할 수 없어 리전만 제한한다
  statement {
    sid       = "Ec2ReadStatus"
    actions   = ["ec2:DescribeInstances"]
    resources = ["*"]

    condition {
      test     = "StringEquals"
      variable = "aws:RequestedRegion"
      values   = [var.region]
    }
  }
}

resource "aws_iam_role_policy" "github_ecs_on_off" {
  count = var.run_stage_enabled ? 1 : 0

  name   = "ecs-on-off"
  role   = aws_iam_role.github_deploy.id
  policy = data.aws_iam_policy_document.github_ecs_on_off[0].json
}
