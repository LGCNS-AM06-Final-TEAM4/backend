package com.yorijori.common.security;

import java.util.UUID;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

public abstract class TestJwtProperties {

    // 한 테스트 JVM의 Spring 설정과 토큰 생성에 같은 값을 쓴다.
    protected static final String TEST_JWT_SECRET = UUID.randomUUID().toString();

    @DynamicPropertySource
    protected static void registerJwtSecret(DynamicPropertyRegistry registry) {
        registry.add("JWT_SECRET", () -> TEST_JWT_SECRET);
    }
}
