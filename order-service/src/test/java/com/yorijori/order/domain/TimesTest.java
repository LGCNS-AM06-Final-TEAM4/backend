package com.yorijori.order.domain;

import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class TimesTest {

    @Test
    void 응답_시각은_UTC_Z_초_단위다() {
        OffsetDateTime kst = OffsetDateTime.of(2026, 12, 19, 11, 25, 26, 123_000_000, ZoneOffset.ofHours(9));
        assertThat(Times.iso(kst)).isEqualTo("2026-12-19T02:25:26Z");
    }

    @Test
    void 초가_0이어도_초를_빼지_않는다() {
        OffsetDateTime t = OffsetDateTime.of(2026, 12, 19, 2, 25, 0, 0, ZoneOffset.UTC);
        assertThat(Times.iso(t)).isEqualTo("2026-12-19T02:25:00Z");
    }

    @Test
    void null이면_null() {
        assertThat(Times.iso(null)).isNull();
    }

    @Test
    void now는_UTC다() {
        assertThat(Times.now().getOffset()).isEqualTo(ZoneOffset.UTC);
        assertThat(Times.now().getNano()).isZero();
    }
}
