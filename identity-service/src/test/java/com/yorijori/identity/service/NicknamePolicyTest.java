package com.yorijori.identity.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.text.Normalizer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NicknamePolicyTest {

    @ParameterizedTest
    @ValueSource(strings = {"요리", "Cook1", "가나다라마바사아자차"})
    void acceptsAllowedCharactersFromTwoToTen(String nickname) {
        assertThat(NicknamePolicy.isValid(nickname)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "김", "가나다라마바사아자차카", "요리 왕", "요리!", "ㅋㅋ", "田中"})
    void rejectsWrongLengthOrCharacters(String nickname) {
        assertThat(NicknamePolicy.isValid(nickname)).isFalse();
    }

    @Test
    void normalizesDecomposedHangul() {
        String decomposed = Normalizer.normalize("요리왕", Normalizer.Form.NFD);

        assertThat(NicknamePolicy.normalize(decomposed)).isEqualTo("요리왕");
    }

    @Test
    void removesOnlyDisallowedCharacters() {
        assertThat(NicknamePolicy.removeDisallowed("김 요리!ㅋ田1")).isEqualTo("김요리1");
    }
}
