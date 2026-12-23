# GitHub Actions → AWS: 액세스 키 없이 OIDC 역할로 접근한다 (CLAUDE.md 6절)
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

# ①단계 권한: ECR에 이미지 올리기만. ECS 배포 · 켜고 끄기 권한은 ③단계에서 더한다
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
