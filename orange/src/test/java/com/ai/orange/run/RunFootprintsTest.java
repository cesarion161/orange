package com.ai.orange.run;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.deploy.DeployProperties;
import com.ai.orange.harness.container.RunnerProperties;
import com.ai.orange.images.ImagesProperties;
import com.ai.orange.run.RunFootprints.Footprint;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

/** What a run of each kind takes of the host while it runs. */
class RunFootprintsTest {

    static final long GIB = 1024L * 1024 * 1024;
    static final long MIB = 1024L * 1024;

    static RunFootprints footprints(RunnerProperties.Isolation isolation, String builder) {
        RunnerProperties runner = new RunnerProperties(isolation, RunnerProperties.Container.defaults(),
                DataSize.ofGigabytes(5));
        ImagesProperties images = new ImagesProperties(builder, "worker/orange-layer.Dockerfile", "2.1.322",
                DataSize.ofGigabytes(30), DataSize.ofGigabytes(15), null, null, Duration.ofDays(7));
        DeployProperties deploy = new DeployProperties(false, Duration.ofMinutes(2), "/opt/orange/DEPLOYED", "2g",
                "/var/lib/orange/releases", Duration.ofMinutes(30), true, Duration.ofMinutes(5), Duration.ofMinutes(70));
        return new RunFootprints(runner, images, deploy);
    }

    @Test
    void processModeIsFree() {
        RunFootprints f = footprints(RunnerProperties.Isolation.PROCESS, "sysbox");
        for (RunKind kind : RunKind.values()) {
            assertThat(f.of(kind, false)).as(kind.dbValue()).isEqualTo(new Footprint(0, false));
            assertThat(f.of(kind, true)).as(kind.dbValue()).isEqualTo(new Footprint(0, false));
        }
    }

    @Test
    void containerModeTakesTheLimits() {
        RunFootprints f = footprints(RunnerProperties.Isolation.CONTAINER, "sysbox");

        assertThat(f.of(RunKind.IMPLEMENT, false)).isEqualTo(new Footprint(2560 * MIB, false));
        assertThat(f.of(RunKind.CI_FIX, false)).isEqualTo(new Footprint(2560 * MIB, false));
        assertThat(f.of(RunKind.VERIFY, false)).isEqualTo(new Footprint(3 * GIB, false));
        assertThat(f.of(RunKind.EVIDENCE_TRIAL, false)).isEqualTo(new Footprint(3 * GIB, false));
        assertThat(f.of(RunKind.IMAGE_BUILD, false)).isEqualTo(new Footprint(3 * GIB, true));
        assertThat(f.of(RunKind.DIFF_REVIEW, false)).isEqualTo(new Footprint(GIB, false));
        assertThat(f.of(RunKind.PLAN, false)).isEqualTo(new Footprint(GIB, false));
        assertThat(f.of(RunKind.DEPLOY_BUILD, false)).as("orange.deploy.build-memory")
                .isEqualTo(new Footprint(2 * GIB, false));
        for (RunKind kind : new RunKind[]{RunKind.INTEGRATE, RunKind.JUDGE, RunKind.BRIEF, RunKind.CHAT, RunKind.DECIDE}) {
            assertThat(f.of(kind, true)).as(kind.dbValue()).isEqualTo(new Footprint(0, false));
        }
    }

    @Test
    void evidenceDockerIsFourGigabytesAndSysbox() {
        RunFootprints f = footprints(RunnerProperties.Isolation.CONTAINER, "sysbox");

        assertThat(f.of(RunKind.VERIFY, true)).isEqualTo(new Footprint(4 * GIB, true));
        assertThat(f.of(RunKind.EVIDENCE_TRIAL, true)).isEqualTo(new Footprint(4 * GIB, true));
        assertThat(f.of(RunKind.IMPLEMENT, true)).as("only evidence runs Docker").isEqualTo(new Footprint(2560 * MIB, false));
    }

    @Test
    void hostBuilderTakesNoSysboxSlot() {
        RunFootprints f = footprints(RunnerProperties.Isolation.CONTAINER, "host");

        assertThat(f.of(RunKind.IMAGE_BUILD, false)).isEqualTo(new Footprint(3 * GIB, false));
    }

    @Test
    void memoryLimitsReadAsDockerDoes() {
        assertThat(RunFootprints.bytes("2560m")).isEqualTo(2560 * MIB);
        assertThat(RunFootprints.bytes("3g")).isEqualTo(3 * GIB);
        assertThat(RunFootprints.bytes("3G")).isEqualTo(3 * GIB);
        assertThat(RunFootprints.bytes("512k")).isEqualTo(512 * 1024);
        assertThat(RunFootprints.bytes("1000")).isEqualTo(1000);
    }
}
