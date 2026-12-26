# GitHub Actions(frontend 레포) → AWS: 앱 화면(web/)을 올리는 역할
#
# backend 역할(github_oidc.tf)과 따로 만든다. 한 역할을 같이 쓰면 프론트 워크플로가 ECR · ECS까지 바꿀 수 있기 때문이다.
# 쓰는 곳: frontend 레포 .github/workflows/deploy.yml
#   aws s3 sync dist s3://<앱 버킷>/web --delete  → ListBucket · PutObject · DeleteObject
#   aws cloudfront create-invalidation             → CreateInvalidation
#
# 같은 버킷에 적재 CSV · 이미지 · 사진이 있어서 web/ 밖은 보거나 지울 수 없게 막는다.
# CloudFront가 있어야 무효화 권한을 하나로 좁힐 수 있고, 그 전에는 올려도 볼 주소가 없어서 ③단계에서 같이 만든다. IAM은 무료다.

data "aws_iam_policy_document" "github_frontend_trust" {
  count = var.run_stage_enabled ? 1 : 0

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

    # frontend 레포의 배포 브랜치(main)에서 돈 워크플로만. backend처럼 바뀌지 않는 ID가 붙는 형식이다 (2026-12-23 확인)
    #   gh api repos/<조직>/frontend/actions/oidc/customization/sub  → use_immutable_subject = true
    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:sub"
      values   = [for b in var.deploy_branches : "repo:${var.github_org}@${var.github_org_id}/${var.github_frontend_repo}@${var.github_frontend_repo_id}:ref:refs/heads/${b}"]
    }
  }
}

resource "aws_iam_role" "github_frontend_deploy" {
  count = var.run_stage_enabled ? 1 : 0

  name                 = "${var.name}-github-frontend-deploy"
  description          = "GitHub Actions (frontend main) deploy role: web/ objects and CloudFront invalidation only"
  assume_role_policy   = data.aws_iam_policy_document.github_frontend_trust[0].json
  max_session_duration = 3600
  tags                 = { Service = "cicd" }
}

data "aws_iam_policy_document" "github_frontend_deploy" {
  count = var.run_stage_enabled ? 1 : 0

  # sync가 무엇이 바뀌었고 무엇을 지울지 보려고 목록을 읽는다. web/ 아래 목록만
  statement {
    sid       = "ListWebPrefix"
    actions   = ["s3:ListBucket"]
    resources = [aws_s3_bucket.app.arn]

    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["${var.cdn_web_prefix}/*"]
    }
  }

  # 로컬 → S3 sync는 객체 내용을 읽지 않아서 GetObject는 넣지 않는다.
  # 이전 버전을 지우는 권한(DeleteObjectVersion)도 없어서, 잘못 지워도 7일 안에는 되돌릴 수 있다 (s3.tf 버전 관리)
  statement {
    sid       = "WriteWebObjects"
    actions   = ["s3:PutObject", "s3:DeleteObject"]
    resources = ["${aws_s3_bucket.app.arn}/${var.cdn_web_prefix}/*"]
  }

  # 우리 배포 하나의 캐시만 비운다
  statement {
    sid       = "InvalidateOurDistribution"
    actions   = ["cloudfront:CreateInvalidation"]
    resources = [aws_cloudfront_distribution.main[0].arn]
  }
}

resource "aws_iam_role_policy" "github_frontend_deploy" {
  count = var.run_stage_enabled ? 1 : 0

  name   = "frontend-deploy"
  role   = aws_iam_role.github_frontend_deploy[0].id
  policy = data.aws_iam_policy_document.github_frontend_deploy[0].json
}
