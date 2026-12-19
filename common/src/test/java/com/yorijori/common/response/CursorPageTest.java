package com.yorijori.common.response;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class CursorPageTest {

    @Test
    void hasNextWhenNextCursorExists() {
        CursorPage<String> page = CursorPage.of(List.of("a", "b"), "cursor-2");

        assertThat(page.items()).containsExactly("a", "b");
        assertThat(page.nextCursor()).isEqualTo("cursor-2");
        assertThat(page.hasNext()).isTrue();
    }

    @Test
    void lastPageHasNoNextCursor() {
        CursorPage<String> page = CursorPage.of(List.of("a"), null);

        assertThat(page.nextCursor()).isNull();
        assertThat(page.hasNext()).isFalse();
    }

    @Test
    void rejectsContradictingCursorAndHasNext() {
        assertThatThrownBy(() -> new CursorPage<>(List.of(), null, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CursorPage<>(List.of(), "cursor", false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void itemsAreNotChangedByCaller() {
        List<String> source = new ArrayList<>(List.of("a"));
        CursorPage<String> page = CursorPage.of(source, null);
        source.add("b");

        assertThat(page.items()).containsExactly("a");
    }
}
