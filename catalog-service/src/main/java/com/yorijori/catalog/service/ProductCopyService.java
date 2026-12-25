package com.yorijori.catalog.service;

import com.yorijori.catalog.dto.ProductCopyResponse;
import com.yorijori.catalog.repository.ProductBatchRepository;
import com.yorijori.catalog.repository.ProductCopyRepository;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ProductCopyService {
    private final ProductCopyRepository repository;
    private final ProductBatchRepository products;

    /** 다음 페이지도 처음 요청한 범위를 유지하도록 updatedSince를 커서에 함께 넣는다. */
    private record Cursor(Instant since, String after) {
        String encode() {
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(((since == null ? "" : since) + "\n" + after).getBytes(StandardCharsets.UTF_8));
        }

        static Cursor decode(String value) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8).split("\n", 2);
                if (parts.length == 2 && !parts[1].isEmpty() && parts[1].indexOf(0) < 0) {
                    return new Cursor(parts[0].isEmpty() ? null : time(parts[0]), parts[1]);
                }
            } catch (IllegalArgumentException e) {
                // Base64가 아니면 아래에서 같은 오류로 응답한다.
            }
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ProductCopyResponse page(String updatedSince, String cursor, int size) {
        if (size < 1 || size > 500) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        Instant since = updatedSince == null ? null : time(updatedSince);
        Cursor from = cursor == null ? new Cursor(since, "") : Cursor.decode(cursor);
        if (since != null && !since.equals(from.since())) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }

        // 한 건 더 읽어 다음 페이지가 있는지 확인한다.
        var found = repository.findAfter(from.after(), from.since(), size + 1);
        boolean hasNext = found.size() > size;
        var rows = hasNext ? found.subList(0, size) : found;
        if (rows.isEmpty()) {
            return new ProductCopyResponse(List.of(), null, false);
        }
        var items = products.findIncludingDeleted(rows.stream().map(ProductCopyRepository.Row::productId).toList());
        return new ProductCopyResponse(
                rows.stream().map(row -> new ProductCopyResponse.Item(items.get(row.productId()), row.deletedAt())).toList(),
                hasNext ? new Cursor(from.since(), rows.get(rows.size() - 1).productId()).encode() : null, hasNext);
    }

    private static Instant time(String value) {
        try {
            // 커서에는 UTC로 넣으므로 연도도 UTC로 확인한다. PostgreSQL이 저장할 수 없는 연도는 입력 오류로 응답한다.
            var time = OffsetDateTime.parse(value).withOffsetSameInstant(ZoneOffset.UTC);
            if (time.getYear() >= 1 && time.getYear() <= 9999) {
                return time.toInstant();
            }
        } catch (DateTimeException e) {
            // 형식이 틀리면 아래에서 같은 오류로 응답한다.
        }
        throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
    }
}
