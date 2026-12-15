package com.ai.orange.run;

import com.ai.orange.deploy.DeployProperties;
import com.ai.orange.harness.container.RunnerProperties;
import com.ai.orange.images.ImagesProperties;
import java.util.Locale;
import org.springframework.stereotype.Component;

/**
 * What a run takes of the host while it runs (R5 spec, admission): the memory limit of its container
 * ({@code orange.runner.container.limits}) and whether it needs the sysbox runtime. A run's containers run one
 * at a time, so the largest one's limit is the run's. In process mode nothing is counted.
 */
@Component
public class RunFootprints {

    /** No container, or not counted. */
    public static final Footprint NONE = new Footprint(0, false);

    /**
     * @param memoryBytes the {@code --memory} of the run's container (its largest, when it has several in turn)
     * @param sysbox      whether that container runs under {@code sysbox-runc}: it takes the one sysbox slot
     */
    public record Footprint(long memoryBytes, boolean sysbox) {}

    private final RunnerProperties runner;
    private final ImagesProperties images;
    private final DeployProperties deploy;

    public RunFootprints(RunnerProperties runner, ImagesProperties images, DeployProperties deploy) {
        this.runner = runner;
        this.images = images;
        this.deploy = deploy;
    }

    /** @param evidenceDocker whether the run's project has {@code evidence-docker} in force */
    public Footprint of(RunKind kind, boolean evidenceDocker) {
        if (!runner.contained()) return NONE;
        return switch (kind) {
            case IMPLEMENT -> limit("implement", false);
            case CI_FIX -> limit("ci_fix", false);
            case VERIFY, EVIDENCE_TRIAL -> evidenceDocker ? limit("evidence-docker", true) : limit("verify", false);
            case IMAGE_BUILD -> limit("builder", !"host".equalsIgnoreCase(images.builder().strip()));
            case DIFF_REVIEW -> limit("diff_review", false);
            case PLAN -> limit("plan", false);
            // Its export container comes after the build and is smaller.
            case DEPLOY_BUILD -> new Footprint(bytes(deploy.buildMemory()), false);
            default -> NONE;
        };
    }

    /** Whether runs are counted at all: only in container mode. */
    public boolean contained() {
        return runner.contained();
    }

    /** The memory budget in bytes; 0 = none (blank, or process mode). */
    public long budgetBytes() {
        return runner.contained() && runner.memoryBudget() != null ? runner.memoryBudget().toBytes() : 0;
    }

    private Footprint limit(String key, boolean sysbox) {
        return new Footprint(bytes(runner.container().limits(key).memory()), sysbox);
    }

    /** A docker memory limit ({@code 2560m}, {@code 3g}) in bytes; its units are powers of 1024. */
    static long bytes(String limit) {
        String s = limit.strip().toLowerCase(Locale.ROOT);
        char unit = s.charAt(s.length() - 1);
        long scale = switch (unit) {
            case 'k' -> 1024L;
            case 'm' -> 1024L * 1024;
            case 'g' -> 1024L * 1024 * 1024;
            default -> 1L;
        };
        String number = Character.isDigit(unit) ? s : s.substring(0, s.length() - 1);
        return Long.parseLong(number) * scale;
    }
}
