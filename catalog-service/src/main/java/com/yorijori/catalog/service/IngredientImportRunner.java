package com.yorijori.catalog.service;

import com.yorijori.catalog.config.IngredientImportProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/** 서버가 켜질 때 설정한 재료사전 파일을 적재한다. 같은 파일이면 바뀌는 것이 없다. */
@Slf4j
@Component
@EnableConfigurationProperties(IngredientImportProperties.class)
@ConditionalOnProperty(name = "catalog.ingredient-import.enabled", havingValue = "true")
@RequiredArgsConstructor
public class IngredientImportRunner implements ApplicationRunner {
    private final IngredientImporter importer;
    private final IngredientImportProperties properties;

    @Override
    public void run(ApplicationArguments args) {
        try {
            var result = importer.importFile(Files.readAllBytes(Path.of(properties.file())), properties.sha256());
            log.info("재료사전을 적재했습니다. {}", result);
        } catch (IOException | RuntimeException e) {
            // 실패해도 기존 재료 데이터는 그대로라서 상품 조회까지 멈추지 않는다.
            log.error("재료사전 적재에 실패했습니다. 기존 데이터를 유지합니다. file={}", properties.file(), e);
        }
    }
}
