package com.ai.orange.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.images.ProjectImages;
import com.ai.orange.images.SysboxWatch;
import com.ai.orange.images.WorkerImage.Variant;
import com.ai.orange.run.RunFootprints.Footprint;
import com.ai.orange.run.RunRepository.QueuedRun;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Why a queued run waits: its project's image, sysbox, or its project's evidence container that did not come up. */
class RunHoldsTest {

    final ProjectImages images = mock(ProjectImages.class);
    final SysboxWatch watch = mock(SysboxWatch.class);
    final ContainerRuntime containers = mock(ContainerRuntime.class);
    final RunHolds holds = new RunHolds(images, watch, containers);
    final UUID project = UUID.randomUUID();

    QueuedRun run(RunKind kind, UUID projectId) {
        return new QueuedRun(UUID.randomUUID(), kind, 100, OffsetDateTime.now(), projectId);
    }

    @Test
    void processModeHoldsNothing() {
        when(containers.enabled()).thenReturn(false);

        assertThat(holds.held(run(RunKind.IMAGE_BUILD, project), new Footprint(0, true))).isEmpty();
        assertThat(holds.held(run(RunKind.IMPLEMENT, project), new Footprint(0, false))).isEmpty();
        verifyNoInteractions(images, watch);
    }

    @Test
    void aSysboxRunWaitsWhileSysboxIsMissing() {
        when(containers.enabled()).thenReturn(true);
        when(containers.sysboxAvailable()).thenReturn(false);

        assertThat(holds.held(run(RunKind.IMAGE_BUILD, project), new Footprint(3L << 30, true)))
                .hasValue(RunHolds.SYSBOX_MISSING);
        verify(watch).sysboxHeld();
        when(containers.sysboxAvailable()).thenReturn(true);
        assertThat(holds.held(run(RunKind.IMAGE_BUILD, project), new Footprint(3L << 30, true))).isEmpty();
    }

    @Test
    void agentRunsWaitForThePlainImageAndVerifiesForTheirVariant() {
        when(containers.enabled()).thenReturn(true);
        when(containers.sysboxAvailable()).thenReturn(true);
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

    @Test
    void aVerifyOnItsTasksOwnImageDoesNotWaitForTheProjects() {
        when(containers.enabled()).thenReturn(true);
        when(containers.sysboxAvailable()).thenReturn(true);
        when(images.held(project, Variant.PLAIN)).thenReturn(true);
        QueuedRun ownImage = run(RunKind.VERIFY, project);
        QueuedRun other = run(RunKind.VERIFY, project);
        when(images.verifiesItsOwnImage(ownImage.id())).thenReturn(true);

        assertThat(holds.held(ownImage, new Footprint(0, false))).as("R5 final review I2").isEmpty();
        assertThat(holds.held(other, new Footprint(0, false))).hasValue(RunHolds.NO_IMAGE);
        QueuedRun implement = run(RunKind.IMPLEMENT, project);
        assertThat(holds.held(implement, new Footprint(0, false))).hasValue(RunHolds.NO_IMAGE);
        verify(images, never()).verifiesItsOwnImage(implement.id());
    }

    @Test
    void aPlainRunOnAHostWithoutSysboxFilesNothing() {
        when(containers.enabled()).thenReturn(true);
        when(containers.sysboxAvailable()).thenReturn(false);

        assertThat(holds.held(run(RunKind.VERIFY, project), new Footprint(3L << 30, false))).isEmpty();
        verify(watch, never()).sysboxHeld();
    }

    @Test
    void anEvidenceDockerRunWaitsWhileItsProjectIsHeld() {
        when(containers.enabled()).thenReturn(true);
        when(containers.sysboxAvailable()).thenReturn(true);
        when(watch.evidenceDockerHeld(project)).thenReturn(true);

        assertThat(holds.held(run(RunKind.VERIFY, project), new Footprint(4L << 30, true)))
                .hasValue(RunHolds.EVIDENCE_DOCKER_HOLD);
        assertThat(holds.held(run(RunKind.EVIDENCE_TRIAL, project), new Footprint(4L << 30, true)))
                .hasValue(RunHolds.EVIDENCE_DOCKER_HOLD);
        assertThat(holds.held(run(RunKind.VERIFY, project), new Footprint(3L << 30, false)))
                .as("a plain verify is not an evidence-docker run").isEmpty();
        assertThat(holds.held(run(RunKind.IMAGE_BUILD, project), new Footprint(3L << 30, true)))
                .as("a build is not held for it").isEmpty();
    }
}
