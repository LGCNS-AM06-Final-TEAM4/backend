package com.yorijori.order.domain;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** WBS 2.6.9: 조합 대표 사진이 깨졌을 때 대신 쓸 상품 사진은 구성 순서대로 사진이 있는 첫 상품이다. */
class ImageFallbackTest {

    @Test
    void 첫_상품_사진이_있으면_첫_상품_사진() {
        assertThat(ImageFallback.firstUsable(List.of("p1.jpg", "p2.jpg"))).isEqualTo("p1.jpg");
    }

    @Test
    void 첫_상품_사진이_없으면_두번째_상품_사진() {
        assertThat(ImageFallback.firstUsable(Arrays.asList(null, "p2.jpg", "p3.jpg"))).isEqualTo("p2.jpg");
        assertThat(ImageFallback.firstUsable(Arrays.asList(" ", "p2.jpg"))).isEqualTo("p2.jpg");
    }

    @Test
    void 앞의_두_상품이_비면_세번째_상품_사진() {
        assertThat(ImageFallback.firstUsable(Arrays.asList(null, "", "p3.jpg"))).isEqualTo("p3.jpg");
    }

    @Test
    void 모든_상품_사진이_없으면_null() {
        assertThat(ImageFallback.firstUsable(Arrays.asList(null, ""))).isNull();
        assertThat(ImageFallback.firstUsable(List.of())).isNull();
        assertThat(ImageFallback.firstUsable(null)).isNull();
    }
}
