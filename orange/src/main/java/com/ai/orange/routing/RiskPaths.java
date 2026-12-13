package com.ai.orange.routing;

import com.ai.orange.worktree.Git;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Whether a diff touches {@code orange.routing.risk.paths}, which makes work risky enough for a
 * review under the {@code risky} convention (remote-first spec §7.3). A diff that cannot be read
 * counts as risky: one review too many is cheaper than one skipped that was due.
 */
@Component
public class RiskPaths {

    private static final Logger log = LoggerFactory.getLogger(RiskPaths.class);

    private final RoutingTable routing;

    public RiskPaths(RoutingTable routing) {
        this.routing = routing;
    }

    /**
     * Whether a path the work changed is a risk path: the diff from where {@code to} left
     * {@code from} (their merge base, as the reviewer reads it) to {@code to}, so a base that moved on
     * since does not count. Renames count by both their paths, and names are read raw (NUL-separated),
     * so a move out of a risk path or a quoted non-ASCII name is not missed.
     */
    public boolean touches(Path repo, String from, String to) {
        return changed(repo, from, to).map(names -> names.stream().anyMatch(routing::isRiskPath)).orElse(true);
    }

    /** Whether one of {@code paths} is a risk path. */
    public boolean anyRisky(List<String> paths) {
        return paths.stream().anyMatch(routing::isRiskPath);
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
