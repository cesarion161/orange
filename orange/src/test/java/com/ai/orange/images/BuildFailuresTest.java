package com.ai.orange.images;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.images.BuildFailures.Kind;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** Build logs as builders print them (spec §6.4): transient or deterministic, and when to try again. */
class BuildFailuresTest {

    private static String log(String name) {
        try (InputStream in = BuildFailuresTest.class.getResourceAsStream("/images/logs/" + name)) {
            if (in == null) throw new IllegalStateException("no log " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void registry429IsTransient() {
        assertThat(BuildFailures.classify(log("registry-429.log"), false)).isEqualTo(Kind.TRANSIENT);
    }

    @Test
    void registry5xxIsTransient() {
        assertThat(BuildFailures.classify(log("registry-5xx.log"), false)).isEqualTo(Kind.TRANSIENT);
    }

    @Test
    void tlsTimeoutIsTransient() {
        assertThat(BuildFailures.classify(log("tls-timeout.log"), false)).isEqualTo(Kind.TRANSIENT);
    }

    @Test
    void connectionResetIsTransient() {
        assertThat(BuildFailures.classify(log("connection-reset.log"), false)).isEqualTo(Kind.TRANSIENT);
    }

    @Test
    void aptTemporaryFailureResolvingIsTransient() {
        assertThat(BuildFailures.classify(log("apt-temporary-failure.log"), false)).isEqualTo(Kind.TRANSIENT);
    }

    @Test
    void apt503IsTransient() {
        assertThat(BuildFailures.classify(log("apt-503.log"), false)).isEqualTo(Kind.TRANSIENT);
    }

    @Test
    void parseErrorIsDeterministic() {
        assertThat(BuildFailures.classify(log("parse-error.log"), false)).isEqualTo(Kind.DETERMINISTIC);
    }

    @Test
    void runNonZeroIsDeterministic() {
        // Its output says "503", but not as a server's answer.
        assertThat(BuildFailures.classify(log("run-nonzero.log"), false)).isEqualTo(Kind.DETERMINISTIC);
        assertThat(BuildFailures.classify(log("run-nonzero.log"), true)).isEqualTo(Kind.DETERMINISTIC);
    }

    @Test
    void aMarkerInTheStepHeaderAloneIsNotTheFailure() {
        String header = "#5 [2/3] RUN curl https://example.invalid/ || echo 'Temporary failure resolving'\n"
                + "#5 ERROR: process \"/bin/sh -c false\" did not complete successfully: exit code: 1\n";
        assertThat(BuildFailures.classify(header, false)).isEqualTo(Kind.DETERMINISTIC);
    }

    @Test
    void aSmokeCheckIsDeterministic() {
        assertThat(BuildFailures.classify("smoke: git\n", false)).isEqualTo(Kind.DETERMINISTIC);
    }

    @Test
    void unknownIsTransientOnceThenDeterministic() {
        String unknown = log("unknown.log");
        assertThat(BuildFailures.classify(unknown, false)).isEqualTo(Kind.UNKNOWN);
        assertThat(BuildFailures.classify(unknown, true)).isEqualTo(Kind.DETERMINISTIC);

        BuildFailures.Next first = BuildFailures.next(1, Kind.UNKNOWN, false);
        assertThat(first.status()).isEqualTo(WorkerImage.RETRYING);
        assertThat(first.retryAfter()).isEqualTo(Duration.ofMinutes(2));
        BuildFailures.Next second = BuildFailures.next(2, Kind.UNKNOWN, true);
        assertThat(second.status()).isEqualTo(WorkerImage.FAILED);
        assertThat(second.retryAfter()).isNull();
    }

    @Test
    void retriesAfter2Then10Then30ThenFails() {
        assertThat(BuildFailures.next(1, Kind.TRANSIENT, false))
                .isEqualTo(new BuildFailures.Next(WorkerImage.RETRYING, Duration.ofMinutes(2)));
        assertThat(BuildFailures.next(2, Kind.TRANSIENT, false))
                .isEqualTo(new BuildFailures.Next(WorkerImage.RETRYING, Duration.ofMinutes(10)));
        assertThat(BuildFailures.next(3, Kind.TRANSIENT, false))
                .isEqualTo(new BuildFailures.Next(WorkerImage.RETRYING, Duration.ofMinutes(30)));
        assertThat(BuildFailures.next(4, Kind.TRANSIENT, false))
                .isEqualTo(new BuildFailures.Next(WorkerImage.FAILED, null));
        assertThat(BuildFailures.next(5, Kind.TRANSIENT, false).status()).isEqualTo(WorkerImage.FAILED);
        // Deterministic fails at once, on any attempt.
        assertThat(BuildFailures.next(1, Kind.DETERMINISTIC, false))
                .isEqualTo(new BuildFailures.Next(WorkerImage.FAILED, null));
    }
}
