package com.ai.orange.text;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;

class AgesTest {

    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-14T12:00:00Z");

    @Test
    void wordsAnAge() {
        assertThat(Ages.of(NOW.minusSeconds(30), NOW)).isEqualTo("just now");
        assertThat(Ages.of(NOW.minusMinutes(12), NOW)).isEqualTo("12 min ago");
        assertThat(Ages.of(NOW.minusHours(3).minusMinutes(10), NOW)).isEqualTo("3 h ago");
        assertThat(Ages.of(NOW.minusHours(49), NOW)).isEqualTo("2 d ago");
    }
}
