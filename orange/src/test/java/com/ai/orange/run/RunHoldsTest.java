package com.ai.orange.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.harness.container.SysboxCheck;
import com.ai.orange.images.ProjectImages;
import com.ai.orange.images.WorkerImage.Variant;
import com.ai.orange.run.RunFootprints.Footprint;
import com.ai.orange.run.RunRepository.QueuedRun;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Why a queued run waits: its project's image, or sysbox. */
class RunHoldsTest {

    final ProjectImages images = mock(ProjectImages.class);
    final SysboxCheck sysbox = mock(SysboxCheck.class);
    final ContainerRuntime containers = mock(ContainerRuntime.class);
    final RunHolds holds = new RunHolds(images, sysbox, containers);
    final UUID project = UUID.randomUUID();

    QueuedRun run(RunKind kind, UUID projectId) {
        return new QueuedRun(UUID.randomUUID(), kind, 100, OffsetDateTime.now(), projectId);
    }

    @Test
    void processModeHoldsNothing() {
        when(containers.enabled()).thenReturn(false);

        assertThat(holds.held(run(RunKind.IMAGE_BUILD, project), new Footprint(0, true))).isEmpty();
        assertThat(holds.held(run(RunKind.IMPLEMENT, project), new Footprint(0, false))).isEmpty();
        verifyNoInteractions(images, sysbox);
    }

    @Test
    void aSysboxRunWaitsWhileSysboxIsMissing() {
        when(containers.enabled()).thenReturn(true);
        when(sysbox.available()).thenReturn(false);

        assertThat(holds.held(run(RunKind.IMAGE_BUILD, project), new Footprint(3L << 30, true)))
                .hasValue(RunHolds.SYSBOX_MISSING);
        when(sysbox.available()).thenReturn(true);
        assertThat(holds.held(run(RunKind.IMAGE_BUILD, project), new Footprint(3L << 30, true))).isEmpty();
    }

    @Test
    void agentRunsWaitForThePlainImageAndVerifiesForTheirVariant() {
        when(containers.enabled()).thenReturn(true);
        when(sysbox.available()).thenReturn(true);
        when(images.held(project, Variant.PLAIN)).thenReturn(true);
        when(images.held(project, Variant.DOCKER)).thenReturn(false);

        assertThat(holds.held(run(RunKind.IMPLEMENT, project), new Footprint(0, false))).hasValue(RunHolds.NO_IMAGE);
        assertThat(holds.held(run(RunKind.CI_FIX, project), new Footprint(0, false))).hasValue(RunHolds.NO_IMAGE);
        assertThat(holds.held(run(RunKind.VERIFY, project), new Footprint(0, false))).hasValue(RunHolds.NO_IMAGE);
        assertThat(holds.held(run(RunKind.VERIFY, project), new Footprint(0, true))).as("evidence-docker: docker")
                .isEmpty();
        assertThat(holds.held(run(RunKind.PLAN, project), new Footprint(0, false))).as("plans never wait").isEmpty();
        assertThat(holds.held(run(RunKind.DIFF_REVIEW, project), new Footprint(0, false)))
                .as("a review starts from the default image").isEmpty();
        assertThat(holds.held(run(RunKind.IMPLEMENT, null), new Footprint(0, false))).as("no project").isEmpty();
    }
}
