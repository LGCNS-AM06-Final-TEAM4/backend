variable "aws_region" {
  description = "AWS 리전 (서울 ap-northeast-2 단일 리전 운영)"
  type        = string
  default     = "ap-northeast-2"

  validation {
    condition     = var.aws_region == "ap-northeast-2"
    error_message = "요리조리 인프라는 AWS 서울 리전(ap-northeast-2)만 허용합니다."
  }
}

variable "project_name" {
  description = "프로젝트 식별자"
  type        = string
  default     = "yorijori"
}

variable "environment" {
  description = "상시 단일 스택 환경명"
  type        = string
  default     = "prod"
}

variable "github_repo" {
  description = "GitHub Actions OIDC 배포 허용 저장소 (owner/repo, main 브랜치 전용)"
  type        = string
  default     = "LGCNS-AM06-Final-TEAM4/backend"
}

variable "vpc_cidr" {
  description = "VPC CIDR 블록"
  type        = string
  default     = "10.40.0.0/16"
}

variable "availability_zones" {
  description = "서울 리전 2개 가용 영역"
  type        = list(string)
  default     = ["ap-northeast-2a", "ap-northeast-2c"]
}

variable "nat_instance_type" {
  description = "아웃바운드 NAT 인스턴스 타입 (OpenAI, Cloudflare Workers AI 호출용)"
  type        = string
  default     = "t4g.nano"
}

variable "db_instance_class" {
  description = "RDS PostgreSQL 18 인스턴스 클래스"
  type        = string
  default     = "db.t4g.micro"
}

variable "db_engine_version" {
  description = "RDS PostgreSQL 엔진 버전"
  type        = string
  default     = "18"
}

variable "db_name" {
  description = "RDS 초기 데이터베이스 이름"
  type        = string
  default     = "yorijori"
}

variable "db_master_username" {
  description = "RDS 마스터 사용자명 (비밀번호는 Secrets Manager 자동 관리)"
  type        = string
  default     = "yorijori_admin"
}

variable "rds_deletion_protection" {
  description = "RDS 삭제 보호 활성화 (운영 기본 true, 개발/테스트 비용 정리 시 tfvars에서 false로 조정)"
  type        = bool
  default     = true
}

variable "rds_skip_final_snapshot" {
  description = "RDS 삭제 시 최종 스냅샷 생략 여부 (운영 기본 false, 개발/테스트 정리 시 tfvars에서 true로 조정)"
  type        = bool
  default     = false
}

variable "rds_backup_retention_period" {
  description = "RDS 자동 백업 보관 일수 (운영 기본 7일, 비용 절감 시 tfvars에서 1로 조정 가능)"
  type        = number
  default     = 7
}

variable "valkey_node_type" {
  description = "ElastiCache Valkey 8 노드 타입 (예약 정지 미지원, 상시 과금)"
  type        = string
  default     = "cache.t4g.micro"
}

variable "valkey_engine_version" {
  description = "ElastiCache Valkey 엔진 버전"
  type        = string
  default     = "8.0"
}

variable "ecs_initial_desired_count" {
  description = "ECS 서비스 초기 태스크 수 (초기 구축 및 야간 절감 기준 0, 평일 09:00 스케줄러가 1로 확장)"
  type        = number
  default     = 0
}

variable "default_image_tag" {
  description = "ECS 태스크 정의 초기 부트스트랩 이미지 태그 (이후 deploy.yml이 커밋 SHA 불변 태그로 갱신)"
  type        = string
  default     = "bootstrap"
}

variable "schedule_timezone" {
  description = "EventBridge 운영 스케줄 타임존"
  type        = string
  default     = "Asia/Seoul"
}

variable "infra_start_cron" {
  description = "평일 08:45 KST NAT 인스턴스 및 RDS 선기동 크론 (09:00 ECS 기동 전 DB 준비 완료 목적)"
  type        = string
  default     = "cron(45 8 ? * MON-FRI *)"
}

variable "weekday_start_cron" {
  description = "평일 09:00 KST ECS 태스크 기동 크론 표현식"
  type        = string
  default     = "cron(0 9 ? * MON-FRI *)"
}

variable "weekday_stop_cron" {
  description = "평일 18:00 KST ECS 태스크 0개 축소 및 NAT/RDS 중지 크론 표현식"
  type        = string
  default     = "cron(0 18 ? * MON-FRI *)"
}

variable "ecs_scheduled_services" {
  description = "EventBridge 예약으로 평일 09:00 기동(1) 및 18:00 중지(0)할 ECS 서비스 이름 목록 (초기 부트스트랩 crash loop 방지를 위해 기본 빈 목록, 첫 deploy.yml 성공 후 9개 서비스 활성화)"
  type        = set(string)
  default     = []
}

variable "llm_mode" {
  description = "combination-service OpenAI 호출 모드 (운영 기본 live, 테스트 시 mock)"
  type        = string
  default     = "live"

  validation {
    condition     = contains(["mock", "live"], var.llm_mode)
    error_message = "llm_mode는 mock 또는 live 중 하나여야 합니다."
  }
}

variable "openai_model" {
  description = "combination-service 기본 OpenAI 모델명"
  type        = string
  default     = "gpt-5.4-mini"
}
