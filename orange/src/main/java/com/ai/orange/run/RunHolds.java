package com.ai.orange.run;

import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.harness.container.SysboxCheck;
import com.ai.orange.images.ProjectImages;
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
    /** It needs {@code sysbox-runc}, which docker does not have. */
    public static final String SYSBOX_MISSING = "sysbox_missing";

    private final ProjectImages images;
    private final SysboxCheck sysbox;
    private final ContainerRuntime containers;

    public RunHolds(ProjectImages images, SysboxCheck sysbox, ContainerRuntime containers) {
        this.images = images;
        this.sysbox = sysbox;
        this.containers = containers;
    }

    /**
     * The reason {@code r} waits, if it does. Agent kinds that start from their project's image need its
     * {@code plain} image; verifies and trials the variant their convention asks for ({@code docker} under
     * {@code evidence-docker}, which is what makes their footprint sysbox). Plans never wait.
     */
    public Optional<String> held(QueuedRun r, Footprint f) {
        if (!containers.enabled() || r.kind() == RunKind.PLAN) return Optional.empty();
        if (f.sysbox() && !sysbox.available()) return Optional.of(SYSBOX_MISSING);
        if (r.projectId() == null) return Optional.empty();
        Variant variant = switch (r.kind()) {
            case IMPLEMENT, CI_FIX -> Variant.PLAIN;
            case VERIFY, EVIDENCE_TRIAL -> f.sysbox() ? Variant.DOCKER : Variant.PLAIN;
            default -> null;
        };
        if (variant == null) return Optional.empty();
        return images.held(r.projectId(), variant) ? Optional.of(NO_IMAGE) : Optional.empty();
    }
}
