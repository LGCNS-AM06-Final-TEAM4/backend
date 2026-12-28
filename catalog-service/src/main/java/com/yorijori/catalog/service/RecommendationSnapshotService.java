package com.yorijori.catalog.service;

import com.yorijori.catalog.dto.RecommendationSnapshotResponse;
import com.yorijori.catalog.dto.RecommendationSnapshotResponse.Available;
import com.yorijori.catalog.dto.RecommendationSnapshotResponse.Unchanged;
import com.yorijori.catalog.exception.RecommendationErrorCode;
import com.yorijori.catalog.repository.RecommendationReleaseRepository;
import com.yorijori.catalog.repository.RecommendationReleaseRepository.Release;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class RecommendationSnapshotService {
    /** 첫 페이지를 받은 뒤 이어 받을 수 있는 시간. 이전 발행판도 이만큼 보관한다. */
    static final int CURSOR_HOURS = 24;

    private final RecommendationReleaseRepository releases;
    private final Clock clock;

    /** 다음 페이지도 처음 받은 발행판에서 읽도록 버전을 커서에 넣는다. 만료 시각은 페이지를 넘겨도 늘어나지 않는다. */
    private record Cursor(long expiresAt, int size, String version, String after) {
        String encode() {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    String.join("\n", Long.toString(expiresAt), Integer.toString(size), version, after)
                            .getBytes(StandardCharsets.UTF_8));
        }

        static Cursor decode(String value) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8).split("\n", 4);
                if (parts.length == 4 && parts[2].startsWith(RecommendationReleaseRepository.PREFIX)
                        && !parts[3].isEmpty() && (parts[2] + parts[3]).indexOf(0) < 0) {
                    return new Cursor(Long.parseLong(parts[0]), checkSize(Integer.parseInt(parts[1])), parts[2], parts[3]);
                }
            } catch (IllegalArgumentException e) {
                // Base64나 숫자가 아니면 아래에서 같은 오류로 응답한다.
            }
            throw invalid();
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RecommendationSnapshotResponse first(int size, String knownVersion, String knownManifestHash) {
        checkSize(size);
        if ((knownVersion == null) != (knownManifestHash == null)) {
            throw invalid();
        }
        Release release = releases.current().filter(found -> "PUBLISHED".equals(found.status()))
                .orElseThrow(() -> new BusinessException(revoked(knownVersion)
                        ? RecommendationErrorCode.SNAPSHOT_REVOKED : RecommendationErrorCode.SNAPSHOT_NOT_READY));
        String hash = release.manifest().get("manifestHash").asString();
        if (release.version().equals(knownVersion) && hash.equals(knownManifestHash)) {
            return new Unchanged("UNCHANGED", release.version(), hash);
        }
        long expiresAt = clock.instant().plus(Duration.ofHours(CURSOR_HOURS)).getEpochSecond();
        return page(release, new Cursor(expiresAt, size, release.version(), ""));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RecommendationSnapshotResponse next(String value) {
        Cursor cursor = Cursor.decode(value);
        // 보관 기간이 끝나 지운 발행판도 만료로 응답한다.
        Release release = releases.find(cursor.version())
                .orElseThrow(() -> new BusinessException(RecommendationErrorCode.SNAPSHOT_CURSOR_EXPIRED));
        if (!"PUBLISHED".equals(release.status())) {
            throw new BusinessException(RecommendationErrorCode.SNAPSHOT_REVOKED);
        }
        if (clock.instant().getEpochSecond() >= cursor.expiresAt()) {
            throw new BusinessException(RecommendationErrorCode.SNAPSHOT_CURSOR_EXPIRED);
        }
        return page(release, cursor);
    }

    /** 줄 발행판이 없을 때 받는 쪽이 가진 판의 사용을 멈춰야 하는지 구분한다. 철회한 판은 지우지 않아 나중에도 찾을 수 있다. */
    private boolean revoked(String knownVersion) {
        return knownVersion != null && knownVersion.startsWith(RecommendationReleaseRepository.PREFIX)
                && knownVersion.indexOf(0) < 0
                && releases.find(knownVersion).filter(found -> "REVOKED".equals(found.status())).isPresent();
    }

    private Available page(Release release, Cursor cursor) {
        // 한 건 더 읽어 다음 페이지가 있는지 확인한다.
        var found = releases.items(release.version(), cursor.after(), cursor.size() + 1);
        boolean hasNext = found.size() > cursor.size();
        var items = hasNext ? found.subList(0, cursor.size()) : found;
        String next = hasNext ? new Cursor(cursor.expiresAt(), cursor.size(), cursor.version(),
                items.get(items.size() - 1).get("productId").asString()).encode() : null;
        return new Available("AVAILABLE", release.version(), release.manifest(), items, next);
    }

    private static int checkSize(int size) {
        if (size < 1 || size > 500) {
            throw invalid();
        }
        return size;
    }

    private static BusinessException invalid() {
        return new BusinessException(CommonErrorCode.VALIDATION_ERROR);
    }
}
