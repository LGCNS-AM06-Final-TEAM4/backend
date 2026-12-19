# ECR: 서비스마다 이미지 저장소 하나
# 이미지는 infra/local/java.Dockerfile(Java 8개) · infra/local/python.Dockerfile(combination)로 빌드해서 올린다 (deploy.yml).
# 모니터링(Prometheus · Grafana)은 공식 이미지를 그대로 써서 저장소를 만들지 않는다.

resource "aws_ecr_repository" "service" {
  for_each = var.services

  name = "${var.name}/${each.key}"
  # 같은 태그(git 커밋 해시)를 덮어쓰지 못하게 해서, 어떤 코드가 배포됐는지 항상 알 수 있게
  image_tag_mutability = "IMMUTABLE"

  image_scanning_configuration {
    scan_on_push = true # 기본 스캔 (무료)
  }

  encryption_configuration {
    encryption_type = "AES256"
  }

  tags = { Service = each.key }
}

# 저장 용량(요금) 관리: 태그 없는 이미지는 1일 뒤, 그 밖에는 최근 10개만 남긴다
resource "aws_ecr_lifecycle_policy" "service" {
  for_each   = aws_ecr_repository.service
  repository = each.value.name

  policy = jsonencode({
    rules = [
      {
        rulePriority = 1
        description  = "untagged 1 day"
        selection = {
          tagStatus   = "untagged"
          countType   = "sinceImagePushed"
          countUnit   = "days"
          countNumber = 1
        }
        action = { type = "expire" }
      },
      {
        rulePriority = 2
        description  = "keep last 10"
        selection = {
          tagStatus   = "any"
          countType   = "imageCountMoreThan"
          countNumber = 10
        }
        action = { type = "expire" }
      }
    ]
  })
}
