package com.ai.orange.images;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The pure parts of the image build: the context stream and the log tail an image keeps. */
class ImageBuilderTest {

    @Test
    void aContextThatFailsBeforeItsFirstByteIsAnErrorAtOnce() throws Exception {
        InputStream in = ImageBuilder.context(out -> {
            throw new IOException("Dockerfile is now behind a link");
        }, UUID.randomUUID());
        CompletableFuture<Throwable> read = CompletableFuture.supplyAsync(() -> {
            try {
                in.readAllBytes();
                return null;
            } catch (IOException e) {
                return e;
            }
        });
        assertThat(read.get(5, TimeUnit.SECONDS)).isInstanceOf(IOException.class)
                .hasMessageContaining("behind a link");
    }

    @Test
    void aContextThatBreaksOffIsAnErrorNotAShorterContext() throws Exception {
        InputStream in = ImageBuilder.context(out -> {
            out.write("part of a tar".getBytes(StandardCharsets.UTF_8));
            throw new IOException("x changed while the context was written");
        }, UUID.randomUUID());
        assertThatThrownBy(in::readAllBytes).isInstanceOf(IOException.class).hasMessageContaining("changed");
    }

    @Test
    void aWholeContextReadsToItsEnd() throws Exception {
        InputStream in = ImageBuilder.context(out -> out.write("all of it".getBytes(StandardCharsets.UTF_8)),
                UUID.randomUUID());
        assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("all of it");
    }

    @Test
    void theTailKeepsTheFailedCheckWhole() {
        String build = "line\n".repeat(100);
        String check = "smoke: git (exit 127)\n" + "out\n".repeat(5);
        String tail = ImageBuilder.tail(build, check);
        assertThat(tail.lines().count()).isEqualTo(ImageBuilder.LOG_TAIL_LINES);
        assertThat(tail).contains("smoke: git (exit 127)");
        assertThat(ImageBuilder.tail("", "smoke: uid")).isEqualTo("smoke: uid");
    }
}
