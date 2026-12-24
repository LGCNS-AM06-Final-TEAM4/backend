package com.yorijori.community.config;

public final class ApiPaths {

    // Gateway의 community-service 라우트와 같은 경로 (API 명세서 v1.0)
    public static final String FEEDS = "/api/v1/feeds";
    public static final String HASHTAGS = "/api/v1/hashtags";

    // 서비스 간 호출 전용. Gateway는 이 경로를 막는다
    public static final String INTERNAL_FEEDS = "/internal/v1/feeds";

    private ApiPaths() {
    }
}
