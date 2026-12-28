package com.yorijori.preference.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.yorijori.common.exception.BusinessException;
import java.text.Normalizer;
import org.junit.jupiter.api.Test;

class SeasoningServiceTest {
    @Test
    void searchKeyNormalizesNfcAndUnicodeWhitespace() {
        String raw = Normalizer.normalize("  집\u00a0\t 된장  ", Normalizer.Form.NFD);
        assertThat(SeasoningService.searchKey(raw)).isEqualTo("집 된장");
    }

    @Test
    void validatesCodePointsAndRejectsUnstorableText() {
        String limit = "🍋".repeat(255);
        assertThat(SeasoningService.searchKey(limit)).isEqualTo(limit);
        for (String invalid : new String[]{null, " \t", "\0", "\ud800", limit + "a"}) {
            assertThatThrownBy(() -> SeasoningService.searchKey(invalid)).isInstanceOf(BusinessException.class);
        }
    }
}
