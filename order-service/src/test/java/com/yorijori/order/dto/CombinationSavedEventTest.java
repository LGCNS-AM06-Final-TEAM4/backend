package com.yorijori.order.dto;

import com.yorijori.order.domain.InvalidEventException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * EVT-005 이름 길이는 글자(코드 포인트) 수로 센다. combination(Python len)·PostgreSQL VARCHAR(255)와 같은 기준.
 * 🍎는 Java String.length()로 2지만 1자다.
 */
class CombinationSavedEventTest {

    private static final String APPLE = "🍎";

    private static CombinationSavedEvent withTitle(String title) {
        return new CombinationSavedEvent("evt-1", "u1", "cmb-1", "DRAFT", 1L, "camping", "COOK", 2, title, null,
                List.of(new CombinationSavedEvent.Item("p1", "p1", 1, "MAIN")), "2026-12-30T01:00:00Z");
    }

    @Test
    void 이모지_255개_이름은_통과한다() {
        String title = APPLE.repeat(255);
        assertThat(title.length()).isEqualTo(510); // UTF-16으로는 510
        assertThatCode(() -> withTitle(title).validate()).doesNotThrowAnyException();
    }

    @Test
    void 이모지_256개_이름은_거절한다() {
        assertThatThrownBy(() -> withTitle(APPLE.repeat(256)).validate())
                .isInstanceOf(InvalidEventException.class)
                .hasMessageContaining("title: 1~255자");
    }

    @Test
    void 한글과_이모지를_섞은_255자는_통과하고_256자는_거절한다() {
        String title = "캠핑".repeat(100) + APPLE.repeat(55); // 200 + 55 = 255자
        assertThatCode(() -> withTitle(title).validate()).doesNotThrowAnyException();
        assertThatThrownBy(() -> withTitle(title + "가").validate()).isInstanceOf(InvalidEventException.class);
    }

    @Test
    void 영문_255자는_통과하고_256자는_거절한다() {
        assertThatCode(() -> withTitle("a".repeat(255)).validate()).doesNotThrowAnyException();
        assertThatThrownBy(() -> withTitle("a".repeat(256)).validate()).isInstanceOf(InvalidEventException.class);
    }

    @Test
    void 빈_이름은_그대로_거절한다() {
        assertThatThrownBy(() -> withTitle(" ").validate()).isInstanceOf(InvalidEventException.class);
    }
}
