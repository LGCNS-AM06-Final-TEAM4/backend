package com.yorijori.identity.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("identity.internal")
public record InternalApiProperties(String apiKey) {
}
