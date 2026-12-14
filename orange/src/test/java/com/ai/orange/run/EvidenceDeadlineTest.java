package com.ai.orange.run;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/** min(2h, max(kind timeout, sum of the commands' timeouts + 5m)). */
class EvidenceDeadlineTest {

    static Duration m(long minutes) {
        return Duration.ofMinutes(minutes);
    }

    @Test
    void growsWithCommands() {
        assertThat(EvidenceRunner.deadline(m(30), List.of(m(60)))).isEqualTo(m(65));
        assertThat(EvidenceRunner.deadline(m(30), List.of(m(20), m(20)))).isEqualTo(m(45));
    }

    @Test
    void cappedAtTwoHours() {
        assertThat(EvidenceRunner.deadline(m(30), List.of(m(60), m(60), m(60)))).isEqualTo(Duration.ofHours(2));
        assertThat(EvidenceRunner.deadline(m(180), List.of())).isEqualTo(Duration.ofHours(2));
    }

    @Test
    void kindTimeoutWhenLarger() {
        assertThat(EvidenceRunner.deadline(m(30), List.of(m(10)))).isEqualTo(m(30));
        assertThat(EvidenceRunner.deadline(m(30), List.of())).isEqualTo(m(30));
    }
}
