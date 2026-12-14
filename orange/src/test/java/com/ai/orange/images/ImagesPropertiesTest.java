package com.ai.orange.images;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class ImagesPropertiesTest {

    @Test
    void blankMirrorSettingsBindAndDefaultsHold() {
        var source = new MapConfigurationPropertySource(Map.of("orange.images.mirror-dir", "", "orange.images.mirror-container", ""));
        ImagesProperties p = new Binder(source).bind("orange.images", ImagesProperties.class).get();
        assertThat(p.builder()).isEqualTo("sysbox");
        assertThat(p.claudeVersion()).isEqualTo("2.1.322");
        assertThat(p.unusedAfter()).isEqualTo(Duration.ofDays(7));
        assertThat(p.maxDisk().toGigabytes()).isEqualTo(30);
        assertThat(p.mirrorDir()).isNull();
    }
}
