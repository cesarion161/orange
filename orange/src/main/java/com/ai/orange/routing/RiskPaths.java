package com.ai.orange.routing;

import com.ai.orange.project.WorkConventions;
import com.ai.orange.worktree.Git;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Whether a diff touches {@code orange.routing.risk.paths}, or the project's own {@code risk-paths}
 * convention, which adds to them (R5 spec §7.4); that makes work risky enough for a review under the
 * {@code risky} convention (remote-first spec §7.3). A diff that cannot be read counts as risky: one
 * review too many is cheaper than one skipped that was due. So does a project entry that is not a glob.
 */
@Component
public class RiskPaths {

    private static final Logger log = LoggerFactory.getLogger(RiskPaths.class);

    private final RoutingTable routing;
    /** A project's own globs ({@link WorkConventions#riskPaths}). */
    private final Function<UUID, List<String>> projectPaths;
    /** The bad globs already logged, as {@code project NUL glob}. */
    private final java.util.Set<String> warned = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @Autowired
    public RiskPaths(RoutingTable routing, WorkConventions conventions) {
        this(routing, conventions::riskPaths);
    }

    RiskPaths(RoutingTable routing, Function<UUID, List<String>> projectPaths) {
        this.routing = routing;
        this.projectPaths = projectPaths;
    }

    /**
     * Whether a path the work changed is a risk path: the diff from where {@code to} left
     * {@code from} (their merge base, as the reviewer reads it) to {@code to}, so a base that moved on
     * since does not count. Renames count by both their paths, and names are read raw (NUL-separated),
     * so a move out of a risk path or a quoted non-ASCII name is not missed.
     */
    public boolean touches(UUID projectIdOrNull, Path repo, String from, String to) {
        return changed(repo, from, to).map(names -> anyRisky(projectIdOrNull, names)).orElse(true);
    }

    /** Whether any risk path is in force for the project: a global one, or one of the project's own. */
    public boolean inForce(UUID projectIdOrNull) {
        return routing.hasRiskPaths()
                || projectIdOrNull != null && !projectPaths.apply(projectIdOrNull).isEmpty();
    }

    /** Whether one of {@code paths} is a risk path: a global one, or one of the project's (none for no project). */
    public boolean anyRisky(UUID projectIdOrNull, List<String> paths) {
        if (paths.stream().anyMatch(routing::isRiskPath)) return true;
        if (projectIdOrNull == null || paths.isEmpty()) return false;
        List<PathMatcher> own = new java.util.ArrayList<>();
        for (String glob : projectPaths.apply(projectIdOrNull)) {
            try {
                own.add(FileSystems.getDefault().getPathMatcher("glob:" + glob));
            } catch (RuntimeException e) {
                // Said once per project and value, not at every decision.
                if (warned.add(projectIdOrNull + "\u0000" + glob)) {
                    log.warn("risk-paths of project {}: {} is not a glob ({}): counting every path as risky",
                            projectIdOrNull, glob, e.getMessage());
                }
                return true;
            }
        }
        return paths.stream().anyMatch(p -> {
            Path plain = Path.of(p);
            Path rooted = Path.of("/" + p);
            return own.stream().anyMatch(m -> m.matches(plain) || m.matches(rooted));
        });
    }

    /**
     * The paths the work changed, read as {@link #touches} reads them; empty (with a warning) when the diff
     * cannot be read.
     */
    public Optional<List<String>> changed(Path repo, String from, String to) {
        if (from == null || from.isBlank() || to == null || to.isBlank()) {
            log.warn("no diff to read in {} ({}..{}): counting it as risky", repo, from, to);
            return Optional.empty();
        }
        try {
            String names = Git.run(repo, Git.QUICK, "diff", "--name-only", "--no-renames", "-z", from + "..." + to);
            return Optional.of(Arrays.stream(names.split("\0")).filter(n -> !n.isEmpty()).toList());
        } catch (RuntimeException e) {
            log.warn("could not read the diff {}..{} in {}: counting it as risky ({})", from, to, repo, e.toString());
            return Optional.empty();
        }
    }
}
