package com.yorijori.catalog.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ProductPriceTest {

    @ParameterizedTest
    @CsvSource({
            "10000.00, 8000.00, 10000, 8000, 20",
            "10000, 9999, 10000, 9999, 0",
            "10000, 0, 10000, 0, 100",
            "0, 0, 0, 0,",
            "7000, 8000, 7000, 8000,",
            ", 8000, , 8000,",
            "10000, , 10000, ,",
            "-100, 8000, , 8000,",
            "10000, 8000.10, 10000, ,",
            "999999999999, 1, 999999999999, 1, 99"
    })
    void calculatesDiscountOnlyForValidIntegerWon(BigDecimal list, BigDecimal sale, Long expectedList,
                                                   Long expectedSale, Integer rate) {
        ProductPrice price = ProductPrice.from(list, sale);
        assertThat(price.listPrice()).isEqualTo(expectedList);
        assertThat(price.salePrice()).isEqualTo(expectedSale);
        assertThat(price.discountRate()).isEqualTo(rate);
    }
}
