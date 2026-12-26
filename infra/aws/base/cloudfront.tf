# ③단계: CloudFront 1개 (AWS 구성도 v41: /api/* → VPC Origin, 나머지 → S3 OAC)
#
#   /api/*          → 비공개 ALB (VPC Origin). 캐시하지 않고 Authorization 등 요청 헤더 · 쿠키 · 쿼리를 그대로 넘긴다
#   /<공개 경로>/*   → S3 같은 경로 (var.cdn_public_prefixes, 기본 images · community). 캐시함
#   그 밖           → S3 앱 화면 경로(var.cdn_web_prefix). 화면 주소(확장자 없는 경로)는 index.html로 바꿔 준다
#
# 적재 CSV 등 위에 없는 경로는 S3 버킷 정책이 CloudFront에도 열어 주지 않아서 403이 된다 (s3.tf).
#
# 화면 새로고침(SPA) 처리를 distribution 전체의 custom_error_response(403 · 404 → index.html)로 하지 않는다.
# 그렇게 하면 /api의 403 · 404 응답까지 index.html로 바뀐다. 대신 기본 동작에만 CloudFront Function을 붙인다.

locals {
  # AWS 관리형 정책 ID (공식 문서에 고정값으로 나옴)
  cf_cache_policy_caching_disabled         = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad" # Managed-CachingDisabled
  cf_cache_policy_caching_optimized        = "658327ea-f89d-4fab-a63d-7e88639e58f6" # Managed-CachingOptimized
  cf_origin_request_all_viewer_except_host = "b689b0a8-53d0-40ab-baf2-68738e2966ac" # Managed-AllViewerExceptHostHeader

  cf_origin_web    = "s3-web"
  cf_origin_assets = "s3-assets"
  cf_origin_api    = "alb-api"
}

# S3는 OAC(서명된 요청)로만 읽는다. 버킷은 계속 비공개
resource "aws_cloudfront_origin_access_control" "app" {
  count = var.run_stage_enabled ? 1 : 0

  name                              = "${var.name}-app-s3"
  description                       = "CloudFront reads the app bucket"
  origin_access_control_origin_type = "s3"
  signing_behavior                  = "always"
  signing_protocol                  = "sigv4"
}

# 비공개 ALB를 CloudFront 원본으로 쓰는 연결. 만들 때 AWS가 VPC 안에 ENI와
# 보안 그룹(CloudFront-VPCOrigins-Service-SG)을 만든다. 배포 완료까지 최대 15분
resource "aws_cloudfront_vpc_origin" "alb" {
  count = var.run_stage_enabled ? 1 : 0

  vpc_origin_endpoint_config {
    name                   = "${var.name}-alb"
    arn                    = aws_lb.main[0].arn
    http_port              = 80
    https_port             = 443
    origin_protocol_policy = "http-only"

    origin_ssl_protocols {
      items    = ["TLSv1.2"]
      quantity = 1
    }
  }

  tags = { Service = "cloudfront" }
}

# 화면 주소(/login, /my/combinations 등 확장자 없는 경로)를 index.html로 바꾼다. 기본 동작에만 붙는다
resource "aws_cloudfront_function" "spa_rewrite" {
  count = var.run_stage_enabled ? 1 : 0

  name    = "${var.name}-spa-rewrite"
  runtime = "cloudfront-js-2.0"
  comment = "Rewrite app routes without a file extension to /index.html"
  publish = true
  code    = <<-EOT
    function handler(event) {
      var request = event.request;
      var uri = request.uri;
      var lastSlash = uri.lastIndexOf('/');
      if (uri.indexOf('.', lastSlash) === -1) {
        request.uri = '/index.html';
      }
      return request;
    }
  EOT
}

resource "aws_cloudfront_distribution" "main" {
  count = var.run_stage_enabled ? 1 : 0

  enabled             = true
  comment             = "${var.name} app + api"
  default_root_object = "index.html"
  http_version        = "http2and3"
  is_ipv6_enabled     = true
  price_class         = "PriceClass_200" # 한국 포함. 남미 · 호주 엣지는 빼서 단가가 높은 곳을 쓰지 않는다

  # 앱 화면: 버킷의 web/ 아래를 사이트 맨 위로
  origin {
    origin_id                = local.cf_origin_web
    domain_name              = aws_s3_bucket.app.bucket_regional_domain_name
    origin_path              = "/${var.cdn_web_prefix}"
    origin_access_control_id = aws_cloudfront_origin_access_control.app[0].id
  }

  # 공개 이미지: 요청 경로 그대로 (/images/a.jpg → images/a.jpg)
  origin {
    origin_id                = local.cf_origin_assets
    domain_name              = aws_s3_bucket.app.bucket_regional_domain_name
    origin_access_control_id = aws_cloudfront_origin_access_control.app[0].id
  }

  # API: 비공개 ALB (VPC Origin)
  origin {
    origin_id   = local.cf_origin_api
    domain_name = aws_lb.main[0].dns_name

    vpc_origin_config {
      vpc_origin_id            = aws_cloudfront_vpc_origin.alb[0].id
      origin_read_timeout      = 30
      origin_keepalive_timeout = 5
    }
  }

  ordered_cache_behavior {
    path_pattern           = "/api/*"
    target_origin_id       = local.cf_origin_api
    viewer_protocol_policy = "https-only" # POST가 리다이렉트로 바뀌지 않게 HTTP는 거부
    allowed_methods        = ["GET", "HEAD", "OPTIONS", "PUT", "POST", "PATCH", "DELETE"]
    cached_methods         = ["GET", "HEAD"]
    compress               = true

    # 캐시하지 않음 + Host를 뺀 모든 요청 헤더(Authorization 포함) · 쿠키 · 쿼리 전달
    cache_policy_id          = local.cf_cache_policy_caching_disabled
    origin_request_policy_id = local.cf_origin_request_all_viewer_except_host

    # WAF를 켰을 때만: 진짜 사용자 IP를 헤더에 넣는다 (waf.tf)
    dynamic "function_association" {
      for_each = aws_cloudfront_function.viewer_ip
      content {
        event_type   = "viewer-request"
        function_arn = function_association.value.arn
      }
    }
  }

  dynamic "ordered_cache_behavior" {
    for_each = var.cdn_public_prefixes
    content {
      path_pattern           = "/${ordered_cache_behavior.value}/*"
      target_origin_id       = local.cf_origin_assets
      viewer_protocol_policy = "redirect-to-https"
      allowed_methods        = ["GET", "HEAD"]
      cached_methods         = ["GET", "HEAD"]
      compress               = true
      cache_policy_id        = local.cf_cache_policy_caching_optimized
    }
  }

  default_cache_behavior {
    target_origin_id       = local.cf_origin_web
    viewer_protocol_policy = "redirect-to-https"
    allowed_methods        = ["GET", "HEAD"]
    cached_methods         = ["GET", "HEAD"]
    compress               = true
    cache_policy_id        = local.cf_cache_policy_caching_optimized

    function_association {
      event_type   = "viewer-request"
      function_arn = aws_cloudfront_function.spa_rewrite[0].arn
    }
  }

  restrictions {
    geo_restriction {
      restriction_type = "none"
    }
  }

  # 도메인이 정해지지 않아 CloudFront 기본 주소(*.cloudfront.net)와 기본 인증서를 쓴다
  viewer_certificate {
    cloudfront_default_certificate = true
  }

  tags = { Name = "${var.name}-cdn", Service = "cloudfront" }
}
