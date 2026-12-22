package com.yorijori.order.client;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** CAT-I01: price=정가, discountPrice=판매가. 판매가가 없으면 미확인이다. */
class ProductInfoTest {

    private static ProductInfo product(Integer price, Integer discountPrice) {
        return new ProductInfo("p1", null, null, "두부", null, List.of(), price, discountPrice, null, false, 1L, "v1");
    }

    @Test
    void 판매가는_discountPrice다() {
        assertThat(product(3000, 2500).salePrice()).isEqualTo(2500);
        assertThat(product(3000, 3000).salePrice()).isEqualTo(3000); // 할인 없음: 판매가 = 정가로 온다
    }

    @Test
    void 판매가가_없으면_정가가_있어도_미확인이다() {
        ProductInfo p = product(3000, null);

        assertThat(p.salePrice()).isNull();
        assertThat(p.isSalePriceUnknown()).isTrue();
    }
}
