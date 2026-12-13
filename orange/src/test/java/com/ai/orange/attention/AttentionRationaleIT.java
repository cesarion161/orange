package com.ai.orange.attention;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class AttentionRationaleIT {

    @Autowired AttentionRepository items;

    @Test
    void resolveKeepsTheRationale() {
        AttentionItem item = items.insert(AttentionItem.PLAN_FAILED, "rat:" + UUID.randomUUID(),
                AttentionItem.NORMAL, null, null, null, "t", "b", null).orElseThrow();
        assertThat(item.rationale()).isNull();

        assertThat(items.resolve(item.id(), "orange", "approve", "small and safe")).isTrue();

        AttentionItem read = items.findById(item.id()).orElseThrow();
        assertThat(read.rationale()).isEqualTo("small and safe");
        assertThat(read.resolution()).isEqualTo("approve");
        assertThat(items.resolve(item.id(), "orange", "again", "x")).isFalse();
    }
}
