package com.yorijori.identity.config;

public final class ApiPaths {

    // Base URL은 /api/v1 (2026-12-19 회의 결정)
    public static final String AUTH = "/api/v1/auth";
    public static final String USERS = "/api/v1/users";
    // Gateway로 노출하지 않는 서비스 간 API
    public static final String INTERNAL = "/internal";
    public static final String INTERNAL_USERS = INTERNAL + "/v1/users";

    private ApiPaths() {
    }
}
