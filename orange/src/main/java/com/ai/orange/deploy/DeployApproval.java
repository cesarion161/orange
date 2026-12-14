package com.ai.orange.deploy;

import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Whether a new head of orange's own project deploys by itself, waits for a tap, or does nothing (R7 spec §5.2).
 * Pure: the first matching rule wins.
 */
public final class DeployApproval {

    public enum Outcome { NOTHING, ASK, DEPLOY }

    /** What to do and why: {@code off}, {@code unknown_base}, {@code migration}, {@code guard}, {@code ask}, {@code auto}. */
    public record Decision(Outcome outcome, String reason) {}

    public static final String OFF = "off";
    public static final String AUTO = "auto";

    private static final String MIGRATIONS = "/db/migration/";

    private DeployApproval() {}

    /** Whether a changed path is a migration: under {@code **}{@code /db/migration/}. */
    public static boolean isMigration(String path) {
        return path != null && ("/" + path).contains(MIGRATIONS);
    }

    /**
     * @param convention   the project's {@code self-deploy} value
     * @param changedFiles the files the diff from the deployed head to the new head changes; empty when it cannot
     *                     be read (the deployed head is not in the mirror)
     * @param isGuard      whether a path is one of the project's guard ({@code risk-paths}) paths
     * @param hasGuards    whether the project has a {@code risk-paths} convention of its own in force (not the
     *                     global one, not {@code orange.routing.risk.paths}): without it {@code auto} asks for every
     *                     deploy ({@code guard})
     */
    public static Decision decide(String convention, Optional<List<String>> changedFiles, Predicate<String> isGuard,
                                  boolean hasGuards) {
        String mode = convention == null ? OFF : convention.strip().toLowerCase(java.util.Locale.ROOT);
        if (!AUTO.equals(mode) && !"ask".equals(mode)) return new Decision(Outcome.NOTHING, "off");
        if (changedFiles.isEmpty()) return new Decision(Outcome.ASK, "unknown_base");
        List<String> files = changedFiles.get();
        if (files.stream().anyMatch(DeployApproval::isMigration)) return new Decision(Outcome.ASK, "migration");
        if (files.stream().anyMatch(isGuard)) return new Decision(Outcome.ASK, "guard");
        if ("ask".equals(mode)) return new Decision(Outcome.ASK, "ask");
        if (!hasGuards) return new Decision(Outcome.ASK, "guard");
        return new Decision(Outcome.DEPLOY, "auto");
    }
}
