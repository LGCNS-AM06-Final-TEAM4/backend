package com.yorijori.catalog.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** sha256은 승인한 재료사전 파일의 해시다. 파일이 승인 뒤에 바뀌었으면 적재하지 않는다. */
@ConfigurationProperties("catalog.ingredient-import")
public record IngredientImportProperties(boolean enabled, String file, String sha256) {}
