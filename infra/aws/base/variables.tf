# 비밀값은 변수로 받지 않는다. 비밀값은 Secrets Manager에만 둔다. 코드와 tfstate에 값이 남지 않게 하려는 것이다.

variable "region" {
  description = "AWS 리전. 서울(ap-northeast-2)만 쓴다"
  type        = string
  default     = "ap-northeast-2"

  validation {
    condition     = var.region == "ap-northeast-2"
    error_message = "리전은 서울(ap-northeast-2)만 쓸 수 있어요."
  }
}

variable "env" {
  description = "환경 이름. 개발 · 시연 공통 환경 하나 (AWS 구성도 v41)"
  type        = string
  default     = "dev"
}

variable "name" {
  description = "리소스 이름 앞에 붙는 말"
  type        = string
  default     = "yorijori"
}

variable "vpc_cidr" {
  type    = string
  default = "10.0.0.0/16"
}

variable "azs" {
  description = "가용 영역 2곳 (ALB · RDS 서브넷 그룹이 2곳 이상을 요구)"
  type        = list(string)
  default     = ["ap-northeast-2a", "ap-northeast-2c"]
}

# 층마다 a · c 서브넷 하나씩 (AWS 구성도 v41: Public / Private App / Private Data)
variable "public_subnet_cidrs" {
  type    = list(string)
  default = ["10.0.0.0/24", "10.0.1.0/24"]
}

variable "app_subnet_cidrs" {
  type    = list(string)
  default = ["10.0.10.0/24", "10.0.11.0/24"]
}

variable "data_subnet_cidrs" {
  type    = list(string)
  default = ["10.0.20.0/24", "10.0.21.0/24"]
}

variable "services" {
  description = "ECS에 올릴 서비스 = ECR 저장소. 값은 컨테이너 포트이고, 각 서비스 설정의 server.port 기본값과 같아야 한다"
  type        = map(number)
  default = {
    "config-server"       = 8888
    "eureka-server"       = 8761
    "gateway"             = 8080
    "identity-service"    = 8081
    "catalog-service"     = 8082
    "preference-service"  = 8084
    "combination-service" = 8085
    "order-service"       = 8086
    "community-service"   = 8087
  }
}

variable "github_org" {
  type    = string
  default = "LGCNS-AM06-Final-TEAM4"
}

variable "github_repo" {
  type    = string
  default = "backend"
}

variable "github_org_id" {
  description = "GitHub 조직 ID (OIDC 토큰의 sub에 들어감. 공개된 값)"
  type        = string
  default     = "356280062"
}

variable "github_repo_id" {
  description = "GitHub 레포 ID (OIDC 토큰의 sub에 들어감. 공개된 값)"
  type        = string
  default     = "1456606004"
}

variable "github_frontend_repo" {
  description = "앱 화면을 배포하는 레포 (github_oidc_frontend.tf)"
  type        = string
  default     = "frontend"
}

variable "github_frontend_repo_id" {
  description = "frontend 레포 ID (OIDC 토큰의 sub에 들어감. 공개된 값)"
  type        = string
  default     = "1456720367"
}

variable "deploy_branches" {
  description = "GitHub Actions가 AWS 역할을 받을 수 있는 브랜치 (협업규칙: main = 배포 기준)"
  type        = list(string)
  default     = ["main"]
}

# ---------- ②단계: 데이터 (사양은 클라우드 사용신청서 v2.11) ----------
variable "data_stage_enabled" {
  description = <<-EOT
    ②단계(RDS · Valkey · 비밀번호 값 · RDS 예약)를 만들지 여부. 켜면 요금이 시작된다.
    켠 뒤에 false로 되돌리면 RDS · Valkey가 삭제 대상이 되니 되돌리지 않는다.
  EOT
  type        = bool
  default     = true
}

variable "db_instance_class" {
  description = "사용신청서: db.t4g.small (vCPU 2 · 2GiB)"
  type        = string
  default     = "db.t4g.small"
}

variable "db_allocated_storage" {
  description = "사용신청서: SSD 20GB"
  type        = number
  default     = 20
}

variable "postgres_engine_version" {
  description = "PostgreSQL 18의 마이너 버전. 로컬 postgres:18 이미지(18.7)와 맞춤"
  type        = string
  default     = "18.7"
}

variable "cache_node_type" {
  description = "사용신청서: cache.t4g.micro (0.5GiB)"
  type        = string
  default     = "cache.t4g.micro"
}

variable "valkey_engine_version" {
  description = "Valkey 8의 마이너 버전. 로컬 valkey:8 이미지(8.1)와 맞춤"
  type        = string
  default     = "8.1"
}

variable "secret_generation" {
  description = <<-EOT
    비밀번호를 새로 만들어 RDS 계정 · Valkey · Secrets Manager에 넣는 '회차'.
    값을 올리면(1 → 2) 다음 apply에서 모든 생성 비밀번호를 다시 만든다 (서비스 재배포 필요).
  EOT
  type        = number
  default     = 1
}

variable "operation_periods" {
  description = <<-EOT
    RDS(③단계부터 NAT 인스턴스도)를 평일 아침에 켜고 저녁에 끄는 기간 (한국시간, 양 끝 포함). ECS 아침 켜기도 이 기간에만 돈다.
    사용신청서 v2.11: 2026.12.18~2027.01.27, 휴강 · 공휴일 12/21 · 12/25 · 12/31 · 1/1 · 1/18 제외.
    ②단계는 12/28(월) 주부터 켜서 12/26 기간부터 둔다. 주말은 cron(MON-FRI)이 거른다.
    이미 시작한 기간은 시작일 없이 만들어진다 (scheduler.tf). 이미 끝난 기간은 목록에서 뺀다.
    기간마다 평일이 하루 이상 있어야 한다 (평일이 없는 기간은 일정이 한 번도 실행되지 않음).
  EOT
  type        = list(object({ start = string, end = string }))
  default = [
    { start = "2026-12-26", end = "2026-12-30" },
    { start = "2027-01-02", end = "2027-01-17" },
    { start = "2027-01-19", end = "2027-01-27" },
  ]
}

variable "rds_deletion_protection" {
  description = "RDS 실수 삭제 방지. 프로젝트 종료 후 정리할 때만 false로 apply한 뒤 삭제한다"
  type        = bool
  default     = true
}

variable "rds_start_cron" {
  description = "RDS 켜기 (한국시간). 09:00 수업 전에 켜지도록 (켜지는 데 5~10분)"
  type        = string
  default     = "cron(40 8 ? * MON-FRI *)"
}

variable "rds_stop_cron" {
  description = "RDS 끄기 (한국시간). 18:00에 ECS를 0개로 줄인 뒤 (③단계 night-down)"
  type        = string
  default     = "cron(10 18 ? * MON-FRI *)"
}

# ---------- ③단계: 실행 (사양은 AWS 구성도 v41 · 클라우드 사용신청서 v2.11) ----------
variable "run_stage_enabled" {
  description = <<-EOT
    ③단계(NAT 인스턴스 · 비공개 ALB · ECS · Cloud Map · CloudFront)를 만들지 여부. 켜면 NAT · ALB 요금이 시작된다.
    ②단계가 먼저 켜져 있어야 한다. 태스크가 RDS · Valkey 주소와 금고 값(DB_PASSWORD 등)을 읽고,
    NAT 시작 · 정지 일정이 ②단계의 Scheduler 역할 · 그룹을 같이 쓰기 때문이다.
    켠 뒤에 false로 되돌리면 ③단계 리소스가 모두 삭제 대상이 되니 되돌리지 않는다.
  EOT
  type        = bool
  default     = true

  validation {
    condition     = !var.run_stage_enabled || var.data_stage_enabled
    error_message = "run_stage_enabled는 data_stage_enabled = true일 때만 켤 수 있어요. 태스크가 RDS · Valkey와 금고 값을 써요."
  }
}

variable "wide_service_rules_enabled" {
  description = "서비스끼리 8080~8888을 넓게 여는 예전 규칙을 켤지. 서비스 연결이 막혔을 때만 잠시 true로 되돌린다 (README의 서비스끼리 부르는 길)"
  type        = bool
  default     = false
}

variable "nat_instance_type" {
  description = "사용신청서: NAT EC2 t4g.micro 1대 (arm64)"
  type        = string
  default     = "t4g.micro"
}

variable "nat_start_cron" {
  description = "NAT 인스턴스 켜기 (한국시간). ECS 태스크를 늘리기(09:00 전후) 전에 켜져 있어야 한다. 켜지는 데 1~2분"
  type        = string
  default     = "cron(40 8 ? * MON-FRI *)"
}

variable "nat_stop_cron" {
  description = "NAT 인스턴스 끄기 (한국시간). 18:00에 ECS를 0개로 줄인 뒤, RDS와 같은 시각"
  type        = string
  default     = "cron(10 18 ? * MON-FRI *)"
}

variable "ecs_start_crons" {
  description = <<-EOT
    ECS 태스크를 1개로 늘리는 예약 (한국시간). 09:00 수업 전에 모두 준비되게 한다.
      platform  08:45  Eureka · Config Server. RDS는 필요 없고 NAT(08:40, 1~2분)만 켜져 있으면 된다
      business  08:50  platform · gateway가 아닌 서비스. RDS(08:40, 5~10분)가 준비될 무렵
      gateway   08:55  마지막
    12월 28~29일 측정: 늘린 뒤 준비되기까지 platform 1분 28초~1분 46초, 업무 서비스 약 2분, gateway 1분 30초~1분 46초.
  EOT
  type        = object({ platform = string, business = string, gateway = string })
  default = {
    platform = "cron(45 8 ? * MON-FRI *)"
    business = "cron(50 8 ? * MON-FRI *)"
    gateway  = "cron(55 8 ? * MON-FRI *)"
  }
}

variable "ecs_stop_cron" {
  description = "ECS 태스크 0개로 줄이기 예비 예약 (한국시간, 휴일 포함 매일). night-down(18:00) 뒤, RDS · NAT 끄기(18:10) 전"
  type        = string
  default     = "cron(5 18 * * ? *)"
}

variable "log_retention_days" {
  description = "ECS 로그(CloudWatch Logs) 보관 기간. 개발 · 시연용이라 짧게 둔다"
  type        = number
  default     = 7
}

variable "ecs_bootstrap_image_tag" {
  description = <<-EOT
    Terraform이 처음 등록하는 태스크 정의의 이미지 태그. 이 태그의 이미지는 ECR에 없다.
    desired_count가 0이라 apply 때는 이미지를 받지 않는다. 실제 이미지(git 커밋 해시)는 deploy.yml이 새 리비전으로 넣는다.
  EOT
  type        = string
  default     = "bootstrap"
}

variable "db_init_image" {
  description = "DB 계정 만들기 작업(db_init.tf)의 이미지. 메이저 버전은 infra/local/versions.env의 POSTGRES_VERSION과 맞춘다"
  type        = string
  default     = "public.ecr.aws/docker/library/postgres:18"
}

variable "catalog_load_fetch_image" {
  description = "상품 적재 작업에서 S3 파일을 받는 이미지 (AWS 공식 CLI). 버전을 고정한다"
  type        = string
  default     = "public.ecr.aws/aws-cli/aws-cli:2.44.8"
}

variable "catalog_load_psql_image" {
  description = "상품 적재 작업에서 psql을 돌리는 이미지. 버전을 고정하고, 메이저 버전은 RDS와 맞춘다"
  type        = string
  default     = "public.ecr.aws/docker/library/postgres:18.7"
}

variable "service_extra_env" {
  description = <<-EOT
    Java 업무 서비스에 더 넣을 환경변수 { 서비스 = { 이름 = 값 } }. 비밀값은 적지 않는다 (금고에 둔다).
    아래는 코드가 읽지만 값을 아직 정하지 못해 비워 둔 것이다. 비어 있으면 코드 기본값(기능 닫힘)으로 뜬다. TODO(team)
      catalog-service    SEARCH_INGREDIENT_DICTIONARY_VERSION, SEARCH_INGREDIENT_DATA_READY
    preference-service의 PREFERENCE_HOME_*, PREFERENCE_SNAPSHOT_*는 여기에 적지 않는다 (var.preference_home이 한꺼번에 넣는다)
  EOT
  type        = map(map(string))
  default     = {}

  validation {
    condition     = length(setsubtract(keys(var.service_extra_env), ["identity-service", "catalog-service", "preference-service", "order-service", "community-service"])) == 0
    error_message = "service_extra_env에는 Java 업무 서비스 5개 이름만 쓸 수 있어요."
  }
}

variable "preference_home" {
  description = <<-EOT
    홈 스와이프를 켜는 값 (preference_home.tf). null이면 꺼짐. 네 값은 catalog에 적재한 배치와 같아야 하고, 하나라도 다르면 홈 카드가 503이다.
      batch_id           상품을 적재한 배치. S3 catalog/<env>/batches/ 아래 폴더 이름. 이 폴더를 지우면 켜질 때 사전을 받지 못한다
      dictionary_version 속성 사전 버전 (추천판 manifest의 dictionaryVersion)
      dictionary_sha256  배치 안 raw/attribute-dictionary.json의 SHA-256
      safety_metadata    알레르기 사전 버전 (catalog-service의 SEARCH_DICTIONARY_VERSION과 같은 값)
  EOT
  type = object({
    batch_id           = string
    dictionary_version = string
    dictionary_sha256  = string
    safety_metadata    = string
  })
  default = {
    batch_id           = "20261228T051105Z-57bab23b"
    dictionary_version = "integrated-numeric-v1.1.0"
    dictionary_sha256  = "a5b810051fdf57c34e97bbe7018ef1b1f764a30c6800f6c5e6926f366132d156"
    safety_metadata    = "ADR-0001-2026-12-18-FINAL"
  }

  validation {
    condition     = var.preference_home == null || can(regex("^[A-Za-z0-9][A-Za-z0-9._-]*$", var.preference_home.batch_id))
    error_message = "batch_id에는 폴더 이름만 적어요. 경로(/)는 적지 않아요."
  }

  validation {
    condition     = var.preference_home == null || can(regex("^[0-9a-f]{64}$", var.preference_home.dictionary_sha256))
    error_message = "dictionary_sha256은 소문자 16진수 64자리여야 해요."
  }

  validation {
    condition     = var.preference_home == null || try(trimspace(var.preference_home.dictionary_version) != "" && trimspace(var.preference_home.safety_metadata) != "", false)
    error_message = "dictionary_version과 safety_metadata를 모두 적어 주세요."
  }
}

variable "combination_llm_mode" {
  description = "combination의 LLM_MODE. live = OpenAI 호출(금고의 OPENAI_API_KEY 연결), mock = 호출 없이 규칙으로 처리(키 연결도 빠짐). 바꾼 뒤 combination을 배포해야 반영된다"
  type        = string
  default     = "live"

  validation {
    condition     = contains(["live", "mock"], var.combination_llm_mode)
    error_message = "combination_llm_mode는 live 또는 mock이어야 해요."
  }
}

variable "combination_generation_data" {
  description = <<-EOT
    조합 생성에 쓰는 비공개 레시피 파일 (generation_worker.tf). null이면 꺼짐: 조합 생성 접수가 503이다.
    key는 앱 버킷 안의 경로, sha256은 그 파일의 해시(소문자)다. 파일을 S3에 올린 뒤에 적는다. 파일 내용은 이 저장소에 적지 않는다.
    상품 배치가 바뀌면 파일도 새로 만들어 두 값을 함께 바꾼다. 바꾼 뒤 combination을 배포해야 반영된다
  EOT
  type        = object({ key = string, sha256 = string })
  default = {
    key    = "private/combination/generation-data.json"
    sha256 = "c92a5a121ff042df9128ac56bd5a3f56fda9475dd86e62993efc43e93f8f6202"
  }

  validation {
    condition     = var.combination_generation_data == null || can(regex("^private/combination/[A-Za-z0-9._-]+\\.json$", var.combination_generation_data.key))
    error_message = "key는 private/combination/ 바로 아래의 .json 파일이어야 해요."
  }

  validation {
    condition     = var.combination_generation_data == null || can(regex("^[0-9a-f]{64}$", var.combination_generation_data.sha256))
    error_message = "sha256은 소문자 16진수 64자리여야 해요."
  }

  validation {
    condition     = var.combination_generation_data == null || length([for p in concat([var.cdn_web_prefix], var.cdn_public_prefixes) : p if p == "private" || startswith(p, "private/")]) == 0
    error_message = "private 경로는 CloudFront로 공개하면 안 돼요 (cdn_web_prefix, cdn_public_prefixes)."
  }
}

variable "combination_worker_enabled" {
  description = <<-EOT
    조합 생성 작업을 처리하는 컨테이너(combination-worker)를 combination 태스크에 더할지 여부 (generation_worker.tf).
    vCPU · 메모리 · 요금은 그대로지만 컨테이너가 11개에서 12개가 된다.
  EOT
  type        = bool
  default     = true

  validation {
    condition     = !var.combination_worker_enabled || var.combination_generation_data != null
    error_message = "combination_worker_enabled는 combination_generation_data를 정한 뒤에 켤 수 있어요. 레시피 파일이 없으면 worker가 처리할 작업이 접수되지 않아요."
  }
}

# 앱 S3 버킷 안의 경로. CloudFront로 공개하는 경로만 적는다 (적재 CSV 경로는 공개하지 않는다)
# TODO(team): 프론트 빌드를 올릴 경로와 공개 이미지 경로 이름은 FE · BE와 확인 전 임시값
variable "cdn_web_prefix" {
  description = "앱 화면(프론트 빌드)을 올리는 경로. CloudFront 기본 동작이 이 경로를 사이트 맨 위로 보여 준다. frontend 레포 deploy.yml의 경로와 같아야 한다"
  type        = string
  default     = "web"
}

variable "cdn_public_prefixes" {
  description = "CloudFront로 공개하는 이미지 경로. /<경로>/* 요청을 같은 경로의 S3 객체로 보낸다"
  type        = list(string)
  default     = ["images", "community"]
}

variable "cdn_blocked_prefixes" {
  description = "공개 경로 안이지만 열지 않는 경로 (presigned 업로드 임시 폴더)"
  type        = list(string)
  default     = ["community/tmp"]
}

# ---------- 모니터링 (1월 3.10.3) ----------
variable "monitoring_enabled" {
  description = <<-EOT
    Prometheus · Grafana 태스크(1 vCPU / 2GB, monitoring.tf)를 만들고 Java 서비스의 지표 주소를 열지 여부.
    태스크 0개로 만들어 apply만으로는 태스크 요금이 없다. 지표 주소는 다음 deploy.yml 실행 뒤에 열린다.
  EOT
  type        = bool
  default     = false

  validation {
    condition     = !var.monitoring_enabled || var.run_stage_enabled
    error_message = "monitoring_enabled는 run_stage_enabled = true일 때만 켤 수 있어요."
  }
}

variable "monitoring_stop_cron" {
  description = "모니터링 태스크를 0개로 줄이는 예약 (한국시간, 매일). night-down(18:00)보다 먼저"
  type        = string
  default     = "cron(55 17 * * ? *)"
}

variable "alarms_enabled" {
  description = "CloudWatch 알림 8개와 SNS 주제(alarms.tf)를 만들지 여부"
  type        = bool
  default     = false

  validation {
    condition     = !var.alarms_enabled || var.run_stage_enabled
    error_message = "alarms_enabled는 run_stage_enabled = true일 때만 켤 수 있어요."
  }
}

variable "alarm_email" {
  description = "알림을 받을 이메일. 저장소가 공개라 여기에 적지 않는다. git이 무시하는 *.auto.tfvars나 TF_VAR_alarm_email로 넘긴다"
  type        = string
  default     = ""
  sensitive   = true
}

# ---------- 보안 서비스 (사용신청서 v2.11에 없지만 WAF · GuardDuty · Access Analyzer 모두 승인받음) ----------
variable "waf_enabled" {
  description = "ALB 앞에 WAF를 둘지 여부 (waf.tf). 켜면 요금이 시작된다. false로 되돌리면 삭제되고 요금이 멈춘다"
  type        = bool
  default     = true

  validation {
    condition     = !var.waf_enabled || var.run_stage_enabled
    error_message = "waf_enabled는 run_stage_enabled = true일 때만 켤 수 있어요. WAF를 붙일 ALB가 ③단계에 있어요."
  }
}

variable "waf_block_enabled" {
  description = "false = 기록만(Count), true = 차단. 기록을 보고 정상 요청이 걸리지 않는지 확인한 뒤에 켠다"
  type        = bool
  default     = false
}

variable "waf_rate_limit" {
  description = "사용자 IP 하나가 5분 동안 보낼 수 있는 API 요청 수. 같은 와이파이를 쓰는 사람은 IP 하나로 합쳐 센다"
  type        = number
  default     = 10000

  validation {
    condition     = var.waf_rate_limit >= 10
    error_message = "waf_rate_limit는 10 이상이어야 해요 (AWS 최솟값)."
  }
}

variable "guardduty_enabled" {
  description = "GuardDuty 기본 탐지를 켤지 여부 (threat_detection.tf). 처음 30일은 무료. false로 되돌리면 탐지 기록도 지워진다"
  type        = bool
  default     = true
}

variable "access_analyzer_enabled" {
  description = "IAM Access Analyzer 외부 접근 분석기(무료)를 만들지 여부 (threat_detection.tf)"
  type        = bool
  default     = true
}
