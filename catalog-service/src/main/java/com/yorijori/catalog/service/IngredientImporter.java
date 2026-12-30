package com.yorijori.catalog.service;

import com.yorijori.catalog.domain.IngredientImportPlan;
import com.yorijori.catalog.dto.IngredientImportFile;
import com.yorijori.catalog.dto.IngredientImportResult;
import com.yorijori.catalog.exception.IngredientImportException;
import com.yorijori.catalog.repository.IngredientImportRepository;
import com.yorijori.catalog.repository.IngredientImportRepository.AliasRow;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

/** 검수한 재료사전 파일로 재료·별칭·상품 연결을 한 트랜잭션에서 바꾼다. */
@Service
@RequiredArgsConstructor
public class IngredientImporter {
    // 상품 ID 001이 숫자 1로 바뀌거나, 잘못 쓴 필드가 조용히 무시되지 않게 엄격하게 읽는다.
    private static final JsonMapper STRICT = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .withCoercionConfig(LogicalType.Textual, config -> config
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();

    private final IngredientImportRepository repository;

    /**
     * @param approvedSha256 승인한 파일의 SHA-256
     * @throws IngredientImportException 파일을 받아들일 수 없을 때. 기존 데이터는 그대로다.
     */
    @Transactional
    public IngredientImportResult importFile(byte[] content, String approvedSha256) {
        String sha256 = sha256(content);
        if (!sha256.equals(approvedSha256)) {
            throw rejected("승인한 해시와 파일 해시가 다름. 파일 " + sha256);
        }
        IngredientImportFile file = read(content);
        repository.lock();
        String version = IngredientImportRepository.PREFIX + sha256;
        var recorded = repository.releaseStatus(version);
        if (recorded.isPresent() && !"PUBLISHED".equals(recorded.get())) {
            throw rejected("철회한 파일: " + version);
        }

        var plan = IngredientImportPlan.of(file, repository.current(file.dictionaryVersion()));
        List<AliasRow> aliases = plan.aliases().stream().map(a -> new AliasRow(
                sha256((a.semanticId() + "\n" + a.normalizedAlias()).getBytes(StandardCharsets.UTF_8)),
                a.semanticId(), a.aliasName(), a.normalizedAlias())).toList();
        var before = repository.visibleIngredients();
        int changed = repository.syncIngredients(file.dictionaryVersion(), plan.ingredients())
                + repository.syncAliases(aliases) + repository.syncLinks(plan.links());
        var result = new IngredientImportResult(version, plan.ingredients().size(), plan.excludedIngredients(), aliases.size(),
                plan.reviews().size() - plan.excludedProducts(), plan.excludedProducts(), plan.links().size(),
                plan.excludedLinks(), changed);
        if (recorded.isEmpty()) {
            repository.insertRelease(version, manifest(file, sha256, result), plan.reviews());
        } else {
            repository.syncReviews(version, plan.reviews());
            if (!repository.currentVersion().equals(Optional.of(version))) {
                repository.touchRelease(version);
            }
        }
        repository.recordAppliedContent(version);
        // 커밋 시각에 가깝게 마지막에 바꾼다.
        var after = repository.visibleIngredients();
        Set<String> touched = new HashSet<>(before.keySet());
        touched.addAll(after.keySet());
        touched.removeIf(id -> Objects.equals(before.get(id), after.get(id)));
        if (!touched.isEmpty()) {
            repository.touchProducts(touched);
        }
        return result;
    }

    private static Map<String, Object> manifest(IngredientImportFile file, String sha256, IngredientImportResult result) {
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("dictionaryVersion", file.dictionaryVersion());
        manifest.put("catalogVersion", file.catalogVersion());
        manifest.put("contentSha256", sha256);
        manifest.put("ingredients", result.ingredients());
        manifest.put("excludedIngredients", result.excludedIngredients());
        manifest.put("aliases", result.aliases());
        manifest.put("verifiedProducts", result.verifiedProducts());
        manifest.put("excludedProducts", result.excludedProducts());
        manifest.put("links", result.links());
        manifest.put("excludedLinks", result.excludedLinks());
        return manifest;
    }

    private static IngredientImportFile read(byte[] content) {
        try {
            IngredientImportFile file = STRICT.readValue(content, IngredientImportFile.class);
            if (file != null) {
                return file;
            }
        } catch (JacksonException e) {
            throw rejected("JSON 형식 오류: " + e.getOriginalMessage());
        }
        throw rejected("빈 파일");
    }

    private static IngredientImportException rejected(String reason) {
        return new IngredientImportException(List.of(reason));
    }

    private static String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
