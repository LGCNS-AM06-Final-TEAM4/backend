# WAF: 비공개 ALB 앞에서 /api/* 요청을 검사한다. waf_enabled = true일 때만 만든다
#
#   CloudFront용 WAF는 미국 리전에 만들어야 해서 쓰지 않는다 (서울 리전만 쓴다).
#   처음에는 모든 규칙이 기록만 한다(Count). waf_block_enabled = true로 바꾸면 차단한다.
#
# 사용자 IP: ALB에 닿는 연결 IP는 CloudFront 쪽 주소라 사용자별로 셀 수 없다.
#   X-Forwarded-For는 WAF가 맨 앞 주소를 쓰는데, 맨 앞은 사용자가 꾸며 보낸 값일 수 있다 (CloudFront는 진짜 IP를 맨 뒤에 붙인다).
#   그래서 CloudFront Function이 진짜 IP를 전용 헤더에 넣고(사용자가 보낸 값은 덮어씀) WAF는 그 헤더로 센다.

locals {
  waf              = var.waf_enabled
  waf_scope        = "REGIONAL" # ALB용. 서울 리전에 만들어진다
  viewer_ip_header = "x-viewer-ip"

  # 음성 업로드(최대 8MB). 소리 파일의 임의 바이트가 공격 문자열로 잘못 잡히지 않게 관리형 규칙에서 뺀다. 횟수 제한은 그대로 적용된다
  waf_voice_path = "/api/v1/ai-shopping/transcriptions"

  # AWS 관리형 규칙 묶음 { 이름 = 검사 순서 }. 용량 합계 700 + 200 + 200, 추가 요금이 없는 1,500 안
  waf_managed_groups = {
    "AWSManagedRulesCommonRuleSet"         = 20 # 공통 공격
    "AWSManagedRulesKnownBadInputsRuleSet" = 30 # 알려진 나쁜 입력
    "AWSManagedRulesSQLiRuleSet"           = 40 # SQL 삽입
  }

  # 차단으로 바꿔도 기록만 하는 규칙. SizeRestrictions_BODY는 8KB가 넘는 본문을 모두 막는다
  waf_always_count = ["SizeRestrictions_BODY"]
}

# 묶음 안의 규칙 이름. 기록만 할 때 규칙마다 Count로 바꿔야 어떤 규칙에 걸렸는지 하나씩 보인다
data "aws_wafv2_managed_rule_group" "main" {
  for_each = local.waf ? local.waf_managed_groups : {}

  name        = each.key
  vendor_name = "AWS"
  scope       = local.waf_scope
}

resource "aws_wafv2_web_acl" "alb" {
  count = local.waf ? 1 : 0

  name        = "${var.name}-alb"
  description = "API requests to the private ALB"
  scope       = local.waf_scope

  default_action {
    allow {}
  }

  # 본문은 ALB 기본값인 앞 8KB만 검사한다. 넘는 부분은 검사하지 않고 통과한다 (늘리면 요청마다 추가 요금)

  rule {
    name     = "rate-limit-per-viewer"
    priority = 10

    action {
      dynamic "count" {
        for_each = var.waf_block_enabled ? [] : [1]
        content {}
      }
      dynamic "block" {
        for_each = var.waf_block_enabled ? [1] : []
        content {}
      }
    }

    statement {
      rate_based_statement {
        limit                 = var.waf_rate_limit
        evaluation_window_sec = 300
        aggregate_key_type    = "FORWARDED_IP"

        # 헤더가 없으면 세지 않는다(AWS 고정 동작). 값이 IP가 아닐 때도 세지 않는다:
        # 세면 그런 요청이 모두 한 사람으로 묶여, 헤더를 넣는 함수가 고장 났을 때 전체 사용자가 막힌다
        forwarded_ip_config {
          header_name       = local.viewer_ip_header
          fallback_behavior = "NO_MATCH"
        }
      }
    }

    visibility_config {
      metric_name                = "rate-limit-per-viewer"
      cloudwatch_metrics_enabled = true
      sampled_requests_enabled   = true
    }
  }

  dynamic "rule" {
    for_each = local.waf_managed_groups
    content {
      name     = rule.key
      priority = rule.value

      # 기록만 할 때는 묶음 전체에도 Count를 걸어 둔다. AWS가 새 규칙을 더해도 차단되지 않는다
      override_action {
        dynamic "count" {
          for_each = var.waf_block_enabled ? [] : [1]
          content {}
        }
        dynamic "none" {
          for_each = var.waf_block_enabled ? [1] : []
          content {}
        }
      }

      statement {
        managed_rule_group_statement {
          name        = rule.key
          vendor_name = "AWS"

          dynamic "rule_action_override" {
            for_each = [
              for r in data.aws_wafv2_managed_rule_group.main[rule.key].rules : r.name
              if !var.waf_block_enabled || contains(local.waf_always_count, r.name)
            ]
            content {
              name = rule_action_override.value
              action_to_use {
                count {}
              }
            }
          }

          scope_down_statement {
            not_statement {
              statement {
                byte_match_statement {
                  search_string         = local.waf_voice_path
                  positional_constraint = "EXACTLY"
                  field_to_match {
                    uri_path {}
                  }
                  text_transformation {
                    priority = 0
                    type     = "NONE"
                  }
                }
              }
            }
          }
        }
      }

      visibility_config {
        metric_name                = rule.key
        cloudwatch_metrics_enabled = true
        sampled_requests_enabled   = true
      }
    }
  }

  # 걸린 요청의 표본(최근 3시간)에 토큰 · 쿠키 · 검색어 · 본문이 보이지 않게 "REDACTED"로 바꾼다. 나중에 로그를 켜도 똑같이 적용된다
  data_protection_config {
    dynamic "data_protection" {
      for_each = {
        SINGLE_HEADER = ["authorization", "cookie", "referer"] # referer: 화면 주소의 쿼리가 붙어 올 수 있다
        QUERY_STRING  = null
        BODY          = null
      }
      content {
        action = "SUBSTITUTION"
        field {
          field_type = data_protection.key
          field_keys = data_protection.value
        }
      }
    }
  }

  visibility_config {
    metric_name                = "${var.name}-alb"
    cloudwatch_metrics_enabled = true
    sampled_requests_enabled   = true
  }

  tags = { Service = "waf" }
}

resource "aws_wafv2_web_acl_association" "alb" {
  count = local.waf ? 1 : 0

  resource_arn = aws_lb.main[0].arn
  web_acl_arn  = aws_wafv2_web_acl.alb[0].arn
}

# 진짜 사용자 IP를 전용 헤더에 넣는다. cloudfront.tf의 /api/* 동작에 붙는다
resource "aws_cloudfront_function" "viewer_ip" {
  count = local.waf ? 1 : 0

  name    = "${var.name}-viewer-ip"
  runtime = "cloudfront-js-2.0"
  comment = "Set the real viewer IP header for WAF rate limiting"
  publish = true
  code    = <<-EOT
    function handler(event) {
      var request = event.request;
      request.headers['${local.viewer_ip_header}'] = { value: event.viewer.ip };
      return request;
    }
  EOT

  # WAF를 끌 때 CloudFront에서 먼저 떼고 나서 지우게 한다. 없으면 쓰는 중인 함수를 지우려다 apply가 실패한다
  lifecycle {
    create_before_destroy = true
  }
}
