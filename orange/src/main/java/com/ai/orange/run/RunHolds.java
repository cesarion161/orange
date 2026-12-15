package com.ai.orange.run;

import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.images.ProjectImages;
import com.ai.orange.images.SysboxWatch;
import com.ai.orange.images.WorkerImage.Variant;
import com.ai.orange.run.RunFootprints.Footprint;
import com.ai.orange.run.RunRepository.QueuedRun;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Why a queued run waits for something other than room (R5 spec §6.1, admission): a held run stays
 * {@code queued}, is never claimed and holds back no other run. In process mode nothing is held.
 */
@Component
public class RunHolds {

    /** Its project has no ready image of the variant it starts from; {@code image_changed} releases it. */
    public static final String NO_IMAGE = "no_image";
    /** It needs {@code sysbox-runc}, which docker does not have ({@link ContainerRuntime#sysboxAvailable}). */
    public static final String SYSBOX_MISSING = "sysbox_missing";
    /**
     * An evidence-docker run whose project's container did not come up less than 10 minutes ago
     * ({@link SysboxWatch}): no hot loop of start, fail and start again.
     */
    public static final String EVIDENCE_DOCKER_HOLD = "evidence_docker_hold";

    private final ProjectImages images;
    private final SysboxWatch watch;
    private final ContainerRuntime containers;

    public RunHolds(ProjectImages images, SysboxWatch watch, ContainerRuntime containers) {
        this.images = images;
        this.watch = watch;
        this.containers = containers;
    }

    /**
     * The reason {@code r} waits, if it does. Agent kinds that start from their project's image need its
     * {@code plain} image; verifies and trials the variant their convention asks for ({@code docker} under
     * {@code evidence-docker}, which is what makes their footprint sysbox), except a verify that starts from its
     * task's own candidate image ({@link ProjectImages#verifiesItsOwnImage}). Plans never wait. A sysbox run held
     * for sysbox files the deployment's item ({@link SysboxWatch#sysboxHeld}).
     */
    public Optional<String> held(QueuedRun r, Footprint f) {
        if (!containers.enabled() || r.kind() == RunKind.PLAN) return Optional.empty();
        if (f.sysbox() && !containers.sysboxAvailable()) {
            watch.sysboxHeld();
            return Optional.of(SYSBOX_MISSING);
        }
        if (r.projectId() == null) return Optional.empty();
        if (f.sysbox() && (r.kind() == RunKind.VERIFY || r.kind() == RunKind.EVIDENCE_TRIAL)
                && watch.evidenceDockerHeld(r.projectId())) {
            return Optional.of(EVIDENCE_DOCKER_HOLD);
        }
        Variant variant = switch (r.kind()) {
            case IMPLEMENT, CI_FIX, DEPLOY_BUILD -> Variant.PLAIN;
            case VERIFY, EVIDENCE_TRIAL -> f.sysbox() ? Variant.DOCKER : Variant.PLAIN;
            default -> null;
        };
        if (variant == null || !images.held(r.projectId(), variant)) return Optional.empty();
        // A task's verify of a head with an image of its own (ready, or one that does not build: its gap) does not
        // wait for the project's: it may be the very task that mends it (R5 final review I2).
        if (r.kind() == RunKind.VERIFY && images.verifiesItsOwnImage(r.id())) return Optional.empty();
        return Optional.of(NO_IMAGE);
    }
}
