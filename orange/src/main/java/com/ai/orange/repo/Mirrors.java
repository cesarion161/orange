package com.ai.orange.repo;

import com.ai.orange.worktree.Git;
import com.ai.orange.worktree.GitAuth;
import com.ai.orange.worktree.GitException;
import com.ai.orange.worktree.Remote;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * orange's mirrors of GitHub repos (remote-first spec §7.1): one bare repository per repo at
 * {@code <root>/<owner>/<name>.git}, with GitHub as {@code origin} and its branches as
 * {@code origin/*}. Task worktrees and the scratch checkouts that close a session's work are made
 * from it, and only orange's own git ever runs in it.
 *
 * <p>Every git command that talks to GitHub goes through here: one at a time per repo (concurrent
 * fetches of one repository fight over its ref locks), authenticated with the owner's token when
 * there is one (builder's call 6).
 */
@Component
public class Mirrors {

    private static final Logger log = LoggerFactory.getLogger(Mirrors.class);

    private final RepoProperties props;
    private final ConcurrentHashMap<RepoKey, ReentrantLock> locks = new ConcurrentHashMap<>();

    public Mirrors(RepoProperties props) {
        this.props = props;
    }

    public Path path(RepoKey key) {
        return Path.of(props.root()).toAbsolutePath().normalize().resolve(key.owner()).resolve(key.name() + ".git");
    }

    /**
     * The mirror of {@code key}, cloned when there is none. An existing mirror is not fetched. A
     * directory at its place that is not a bare repository (a clone a crash cut short) is made again.
     *
     * @throws GitException when GitHub cannot be read
     */
    public Path ensure(RepoKey key) {
        Path mirror = path(key);
        if (isMirror(mirror)) return mirror;
        return locked(key, () -> {
            if (isMirror(mirror)) return mirror;
            clone(key, mirror);
            return mirror;
        });
    }

    /** Brings the mirror's {@code origin/*} up to date with GitHub, cloning it first when needed. */
    public void fetch(RepoKey key) {
        Path mirror = ensure(key);
        locked(key, () -> Git.run(mirror, Git.SLOW, auth(key), "fetch", "--quiet", "--prune", "origin"));
    }

    /** Fetch and push for {@code key}, through this class. */
    public Remote remote(RepoKey key) {
        return new Remote() {
            @Override
            public void fetch() {
                Mirrors.this.fetch(key);
            }

            @Override
            public void push(Path dir, String... refspecs) {
                List<String> args = new ArrayList<>(List.of("push", "--quiet", "origin"));
                args.addAll(List.of(refspecs));
                locked(key, () -> Git.run(dir, Git.SLOW, auth(key), args.toArray(String[]::new)));
            }

            @Override
            public String toString() {
                return "origin of " + key;
            }
        };
    }

    /** The owner's token when the repo is reached over https, else no credentials at all. */
    public GitAuth auth(RepoKey key) {
        if (!key.cloneUrl(props.githubUrl()).startsWith("https://")) return GitAuth.anonymous();
        return props.tokenFor(key.owner()).map(GitAuth::token).orElseGet(GitAuth::anonymous);
    }

    /** GitHub's default branch, as the mirror last saw it ({@code origin/HEAD}). */
    public Optional<String> defaultBranch(RepoKey key) {
        Path mirror = path(key);
        if (!isMirror(mirror)
                || Git.exitCode(mirror, Git.QUICK, "symbolic-ref", "--quiet", "refs/remotes/origin/HEAD") != 0) {
            return Optional.empty();
        }
        String ref = Git.run(mirror, Git.QUICK, "symbolic-ref", "--short", "refs/remotes/origin/HEAD").strip();
        return Optional.of(ref.startsWith("origin/") ? ref.substring("origin/".length()) : ref).filter(b -> !b.isBlank());
    }

    /** The commit GitHub's {@code branch} was at when the mirror last fetched; empty when it has no such branch. */
    public Optional<String> branchHead(RepoKey key, String branch) {
        Path mirror = path(key);
        String ref = "refs/remotes/origin/" + branch;
        if (!isMirror(mirror) || branch == null || branch.isBlank() || branch.startsWith("-")
                || Git.exitCode(mirror, Git.QUICK, "rev-parse", "--verify", "--quiet", ref + "^{commit}") != 0) {
            return Optional.empty();
        }
        return Optional.of(Git.run(mirror, Git.QUICK, "rev-parse", ref + "^{commit}").strip());
    }

    /**
     * The files that differ between the commits {@code from} and {@code to} in the mirror ({@code git diff
     * --name-only from to}; a rename counts by both its paths, names read raw); empty when either is not a
     * commit the mirror has.
     */
    public Optional<List<String>> changedFiles(RepoKey key, String from, String to) {
        Path mirror = path(key);
        if (!isMirror(mirror) || !hasCommit(mirror, from) || !hasCommit(mirror, to)) return Optional.empty();
        String names = Git.run(mirror, Git.QUICK, "diff", "--name-only", "--no-renames", "-z", from, to, "--");
        return Optional.of(java.util.Arrays.stream(names.split("\0")).filter(n -> !n.isEmpty()).toList());
    }

    /**
     * The commits {@code to} has and {@code from} has not, newest first, as {@code <short sha> <subject>}, at most
     * {@code max}; with {@code from} null or not a commit of the mirror, the last {@code max} commits of {@code to}.
     */
    public List<String> subjects(RepoKey key, String from, String to, int max) {
        Path mirror = path(key);
        if (!isMirror(mirror) || !hasCommit(mirror, to)) return List.of();
        String range = hasCommit(mirror, from) ? from + ".." + to : to;
        String out = Git.run(mirror, Git.QUICK, "log", "--no-color", "--format=%h %s", "-n", String.valueOf(max),
                range, "--");
        return out.lines().filter(l -> !l.isBlank()).toList();
    }

    /** Whether the commit {@code ancestor} is {@code descendant} or one of its ancestors; false when either is unknown. */
    public boolean isAncestor(RepoKey key, String ancestor, String descendant) {
        Path mirror = path(key);
        if (!isMirror(mirror) || !hasCommit(mirror, ancestor) || !hasCommit(mirror, descendant)) return false;
        return Git.exitCode(mirror, Git.QUICK, "merge-base", "--is-ancestor", ancestor, descendant) == 0;
    }

    /** Whether {@code sha} is a full or short hex object name of a commit in {@code mirror}. */
    private static boolean hasCommit(Path mirror, String sha) {
        return sha != null && sha.matches("[0-9a-f]{7,64}")
                && Git.exitCode(mirror, Git.QUICK, "cat-file", "-e", sha + "^{commit}") == 0;
    }

    private void clone(RepoKey key, Path mirror) {
        Path tmp = mirror.resolveSibling(mirror.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            Files.createDirectories(mirror.getParent());
            if (Files.exists(mirror)) {
                // Never deleted: it may hold task branches and session refs. Moved aside for a person to look at.
                Path aside = mirror.resolveSibling(mirror.getFileName() + ".broken-" + System.currentTimeMillis());
                Files.move(mirror, aside, StandardCopyOption.ATOMIC_MOVE);
                log.error("{} is not a bare git repository; moved it to {} and cloning {} again", mirror, aside, key);
            }
            Git.run(mirror.getParent(), Git.QUICK, "init", "--quiet", "--bare", tmp.toString());
            Git.run(tmp, Git.QUICK, "remote", "add", "origin", key.cloneUrl(props.githubUrl()));
            Git.run(tmp, Git.SLOW, auth(key), "fetch", "--quiet", "--prune", "origin");
            if (Git.exitCode(tmp, Git.SLOW, auth(key), "remote", "set-head", "origin", "--auto") != 0) {
                log.warn("could not learn the default branch of {}", key);
            }
            Files.move(tmp, mirror, StandardCopyOption.ATOMIC_MOVE);
            log.info("mirrored {} at {}", key, mirror);
        } catch (IOException e) {
            throw new UncheckedIOException("could not make the mirror of " + key + " at " + mirror, e);
        } finally {
            try {
                deleteRecursively(tmp);
            } catch (IOException e) {
                log.warn("could not remove {}: {}", tmp, e.getMessage());
            }
        }
    }

    /** Whether {@code dir} is a bare git repository of its own (never one of a directory above it). */
    private static boolean isMirror(Path dir) {
        if (!Files.isDirectory(dir)) return false;
        try {
            return Git.exitCode(dir.getParent(), Git.QUICK, "--git-dir=" + dir, "rev-parse", "--is-bare-repository") == 0
                    && Git.run(dir.getParent(), Git.QUICK, "--git-dir=" + dir, "rev-parse", "--is-bare-repository")
                            .strip().equals("true");
        } catch (GitException e) {
            // A git that hangs says nothing about the directory: never take that for "not a mirror".
            if (e.timedOut()) throw e;
            return false;
        }
    }

    private <T> T locked(RepoKey key, Supplier<T> work) {
        ReentrantLock lock = locks.computeIfAbsent(key, k -> new ReentrantLock());
        lock.lock();
        try {
            return work.get();
        } finally {
            lock.unlock();
        }
    }

    private static void deleteRecursively(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (Stream<Path> walk = Files.walk(p)) {
            for (Path f : walk.sorted((a, b) -> b.compareTo(a)).toList()) Files.deleteIfExists(f);
        }
    }
}
