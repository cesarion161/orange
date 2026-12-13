package com.ai.orange.run;

import com.ai.orange.harness.HarnessProperties;
import com.ai.orange.project.WorkConventions;
import com.ai.orange.repo.Mirrors;
import com.ai.orange.repo.Repo;
import com.ai.orange.repo.RepoRepository;
import com.ai.orange.worktree.Git;
import com.ai.orange.worktree.GitException;
import com.ai.orange.worktree.RepoUnavailableException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.stereotype.Component;

/**
 * The head of a project's base, read from its mirror by orange's own git, and a checkout of it that no
 * container ever sees: what the detectors read (the evidence trial's commands, a project's worker image).
 */
@Component
public class BaseCheckouts {

    /**
     * @param repo   the project's first repo
     * @param mirror its mirror, just fetched
     * @param branch the base branch
     * @param ref    {@code refs/remotes/origin/<branch>} in the mirror
     * @param sha    the commit {@code ref} is at
     */
    public record BaseHead(Repo repo, Path mirror, String branch, String ref, String sha) {}

    /** Reads a checkout. */
    public interface Reader<T> {
        T read(Path checkout) throws IOException;
    }

    private final RepoRepository repos;
    private final Mirrors mirrors;
    private final WorkConventions work;
    private final RunWorkspaces workspaces;
    private final HarnessProperties harness;

    public BaseCheckouts(RepoRepository repos, Mirrors mirrors, WorkConventions work, RunWorkspaces workspaces,
                         HarnessProperties harness) {
        this.repos = repos;
        this.mirrors = mirrors;
        this.work = work;
        this.workspaces = workspaces;
        this.harness = harness;
    }

    /**
     * The head of {@code origin/<base>} of the project's first repo, after a fetch of its mirror. Empty when
     * there is none: no repo, a mirror that cannot be fetched, a base that is not a branch name or that the
     * repo lacks; {@code whyNot} hears why (not for a project without a repo).
     */
    public Optional<BaseHead> head(UUID projectId, Consumer<String> whyNot) {
        List<Repo> own = repos.ofProject(projectId);
        if (own.isEmpty()) return Optional.empty();
        Repo repo = own.getFirst();
        Path mirror;
        try {
            mirrors.fetch(repo.key());
            mirror = mirrors.path(repo.key());
        } catch (GitException | RepoUnavailableException e) {
            whyNot.accept("could not fetch " + repo.key() + ": " + e.getMessage());
            return Optional.empty();
        }
        String base = baseBranch(projectId, repo);
        if (base.startsWith("-") || Git.exitCode(mirror, Git.QUICK, "check-ref-format", "--branch", base) != 0) {
            whyNot.accept("\"" + base + "\" is not a branch name");
            return Optional.empty();
        }
        String ref = "refs/remotes/origin/" + base;
        if (Git.exitCode(mirror, Git.QUICK, "rev-parse", "--verify", "--quiet", ref) != 0) {
            whyNot.accept(repo.key() + " has no branch " + base);
            return Optional.empty();
        }
        String sha = Git.run(mirror, Git.QUICK, "rev-parse", ref + "^{commit}").strip();
        return Optional.of(new BaseHead(repo, mirror, base, ref, sha));
    }

    /** The {@code base-branch} convention, else the repo's default branch, else GitHub's, else {@code main}. */
    public String baseBranch(UUID projectId, Repo repo) {
        return work.baseBranch(projectId, null)
                .or(() -> Optional.ofNullable(repo.defaultBranch()).filter(b -> !b.isBlank()))
                .or(() -> mirrors.defaultBranch(repo.key()))
                .orElse("main");
    }

    /**
     * {@code reader} on a checkout of {@code head} made by orange's git under the run root, deleted
     * afterwards. Only orange's own code reads it; no container ever holds it.
     */
    public <T> T read(BaseHead head, String prefix, Reader<T> reader) throws IOException {
        Path dir = harness.runRoot().resolve(prefix + "-" + UUID.randomUUID()).toAbsolutePath();
        try {
            return reader.read(workspaces.cloneRef(head.mirror(), head.ref(), dir));
        } finally {
            workspaces.discard(dir);
            try {
                Files.deleteIfExists(dir);
            } catch (IOException ignored) {
                // left for RunRetention
            }
        }
    }
}
