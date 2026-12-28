# Cloud Map: ECS 태스크끼리 부르는 고정 주소 (VPC 안에서만 조회된다)
#
#   platform    eureka · config. 둘이 한 태스크라 IP가 같아서 이름 하나로 두 포트를 쓴다
#               http://platform.<name>.internal:8761/eureka/ , http://platform.<name>.internal:8888
#   combination은 Eureka에 등록한다. gateway는 lb://combination-service를 쓰고, 필요하면 이 고정 주소도 유지한다
#               http://combination.<name>.internal:8085
#   preference  catalog의 상품 검색이 Eureka 대신 이 주소로 알레르기 정보를 묻는다. combination도 쓸 예정
#               http://preference.<name>.internal:8084
#   catalog     combination이 상품 후보·현재가를 물을 때 쓰는 주소
#               http://catalog.<name>.internal:8082
#   order       combination이 조합 저장 상태(ORD-I05)를 물을 때 쓰는 주소
#               http://order.<name>.internal:8086
# preference · catalog · order는 Eureka에도 그대로 등록한다. 위에 적지 않은 호출은 Eureka로 찾는다.
#
# 여기서는 이름만 만든다. 태스크 IP는 ③단계에서 ECS 서비스가 뜰 때 ECS가 등록하므로, 그 전에는 조회해도 답이 없다.
# 요금은 사설 호스팅 영역 1개 몫뿐이다 (이름 · ECS가 등록하는 태스크 · 사설 DNS 조회는 무료).

locals {
  cloud_map_namespace = "${var.name}.internal"
  # ECS 서비스 이름 → Cloud Map 이름
  cloud_map_names = {
    "platform"            = "platform"
    "combination-service" = "combination"
    "preference-service"  = "preference"
    "catalog-service"     = "catalog"
    "order-service"       = "order"
  }
}

# 이름공간 이름은 만든 뒤에 못 바꾼다 (바꾸면 아래 이름까지 모두 다시 만든다)
resource "aws_service_discovery_private_dns_namespace" "main" {
  name        = local.cloud_map_namespace
  description = "eureka + config (platform) and combination addresses"
  vpc         = aws_vpc.main.id
  tags        = { Service = "cloudmap" }
}

resource "aws_service_discovery_service" "main" {
  for_each = local.cloud_map_names
  name     = each.value

  dns_config {
    namespace_id   = aws_service_discovery_private_dns_namespace.main.id
    routing_policy = "MULTIVALUE"

    dns_records {
      type = "A"
      ttl  = 10
    }
  }

  # ECS 컨테이너 헬스체크 결과를 Cloud Map이 받게 한다 (AWS 권장, 무료). 만든 뒤에는 추가할 수 없어 처음부터 넣는다.
  # 값은 AWS가 항상 1로 쓴다. deprecated 경고가 나와도 지우지 않는다: 빈 블록이면 AWS에 전달되지 않고 plan마다 다시 만들려고 한다
  health_check_custom_config {
    failure_threshold = 1
  }

  tags = { Service = each.key }
}
