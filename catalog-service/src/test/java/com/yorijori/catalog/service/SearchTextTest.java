package com.yorijori.catalog.service;

import static org.junit.jupiter.api.Assertions.*;
import com.yorijori.catalog.domain.SearchText;
import com.yorijori.common.exception.BusinessException;
import java.util.List;
import org.junit.jupiter.api.Test;

class SearchTextTest {
    @Test
    void nfkcUnicodeWhitespaceAndRootLowercase() {
        assertEquals("abc 만두", SearchText.keyword("\u3000ＡＢＣ\u00a0  만두  "));
        assertEquals("%_", SearchText.keyword("%_"));
        assertEquals("가", SearchText.keyword("가"));
    }

    @Test
    void rejectsBlankControlAndOverflowWithoutTruncation() {
        for (String value : List.of("", "  ", "\u3000", "a\u0000", "a".repeat(256))) {
            assertThrows(BusinessException.class, () -> SearchText.keyword(value));
        }
        assertEquals(255, SearchText.keyword("😀".repeat(255)).codePointCount(0, 510));
    }

    @Test
    void originalIdsSortByCodePointIncludingSupplementaryCharacters() {
        assertEquals(List.of("001", "01", "1", "10", "2", "\uE000", "😀"),
                List.of("😀", "2", "1", "10", "001", "\uE000", "01").stream().sorted(SearchText::compareIds).toList());
    }
}
