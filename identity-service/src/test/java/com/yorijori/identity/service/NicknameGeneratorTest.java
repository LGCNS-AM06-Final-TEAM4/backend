package com.yorijori.identity.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.yorijori.identity.config.AuthProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class NicknameGeneratorTest {

    private final NicknameGenerator generator =
            new NicknameGenerator(new AuthProperties(null, null, new AuthProperties.Nickname(4, 5)));

    @ParameterizedTest
    @CsvSource({"홍길동!!,홍길동", "Hong Gil-dong,HongGildon", "김 요리 1,김요리1"})
    void keepsOnlyAllowedCharactersUpToTen(String name, String expected) {
        assertThat(generator.generate(name, nickname -> false)).isEqualTo(expected);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "김", "!!", "田中"})
    void usesDefaultNameWhenTooShort(String name) {
        assertThat(generator.generate(name, nickname -> false)).matches("요리사\\d{4}");
    }

    @Test
    void addsNumberWithinTenCharactersWhenTaken() {
        assertThat(generator.generate("HongGildong", "HongGildon"::equals)).matches("HongGi\\d{4}");
    }
}
