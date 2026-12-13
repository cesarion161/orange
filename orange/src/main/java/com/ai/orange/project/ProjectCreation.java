package com.ai.orange.project;

import com.ai.orange.evidence.EvidenceCommands;
import com.ai.orange.evidence.EvidenceProperties;
import com.ai.orange.repo.GithubRepos;
import com.ai.orange.repo.Mirrors;
import com.ai.orange.repo.Repo;
import com.ai.orange.repo.RepoKey;
import com.ai.orange.repo.RepoProperties;
import com.ai.orange.repo.RepoRepository;
import com.ai.orange.worktree.GitException;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A project the user asks for from the steering tab ({@code orange_project_create}; remote-first spec
 * §7.1): active at once, with no proposal item, on an existing GitHub repo or on one orange creates.
 * The repo is cloned (its mirror) before anything is recorded, so a repo orange cannot read creates
 * nothing. Evidence commands given here are the user's own word and are put in force.
 *
 * <p>Also where a repo is tracked ({@link #track}): orange never makes a repo the user works in a
 * project of its own accord (the user's decision of 2026-12-13); the user says so with
 * {@code orange_track} or the plugin's {@code /orange:track}.
 */
@Service
public class ProjectCreation {

    private static final Logger log = LoggerFactory.getLogger(ProjectCreation.class);
    /** A repo GitHub has just created may take a moment before it can be cloned. */
    static final int CLONE_ATTEMPTS = 3;
    static final Duration CLONE_RETRY = Duration.ofSeconds(2);

    private final ProjectService projects;
    private final RepoRepository repos;
    private final RepoProperties repoProps;
    private final GithubRepos github;
    private final Mirrors mirrors;
    private final SpaceService space;
    private final ProjectRepository projectRepos;
    private final DSLContext dsl;
    private final TransactionTemplate tx;

    public ProjectCreation(ProjectService projects, RepoRepository repos, RepoProperties repoProps, GithubRepos github,
                           Mirrors mirrors, SpaceService space, ProjectRepository projectRepos, DSLContext dsl,
                           PlatformTransactionManager txManager) {
        this.dsl = dsl;
        this.projects = projects;
        this.projectRepos = projectRepos;
        this.repos = repos;
        this.repoProps = repoProps;
        this.github = github;
        this.mirrors = mirrors;
        this.space = space;
        this.tx = new TransactionTemplate(txManager);
    }

    /**
     * @param repoRef    {@code owner/name}; with {@code createRepo} also a bare name (the owner is the one
     *                   orange has a token for), or blank for a repo named after the project; blank without
     *                   {@code createRepo} is a project of no repo
     * @param createRepo create the repo on GitHub first (private, with a first commit)
     * @param evidence   the evidence convention to put in force (a list of commands); null for none
     * @throws IllegalArgumentException saying what to correct; nothing is recorded then (a repo GitHub
     *                                  already created stays, and the message says to retry without
     *                                  {@code create})
     */
    public Project create(String name, String summary, String repoRef, boolean createRepo, JsonNode evidence) {
        return create(name, summary, repoRef, createRepo, evidence, SpaceService.Author.USER);
    }

    /** As {@link #create(String, String, String, boolean, JsonNode)}, with the evidence convention recorded as {@code author}'s. */
    public Project create(String name, String summary, String repoRef, boolean createRepo, JsonNode evidence,
                          SpaceService.Author author) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("a project needs a name");
        String projectName = name.strip();
        projects.find(projectName).ifPresent(p -> {
            throw new IllegalArgumentException("project name is taken: " + projectName + (Project.PROPOSED.equals(p.status())
                    ? " (orange proposed it from a session; activate it with orange_project_update project="
                            + p.name() + " status=active)" : ""));
        });
        if (evidence != null && !evidence.isNull()) checkEvidence(evidence);

        RepoKey wanted = key(projectName, repoRef == null ? "" : repoRef.strip(), createRepo);
        RepoKey key = wanted;
        if (key != null) {
            repos.findByKey(wanted).filter(r -> r.projectId() != null).ifPresent(r -> {
                Project owner = projects.find(r.projectId().toString()).orElse(null);
                String ownerName = owner == null ? r.projectId().toString() : owner.name();
                throw new IllegalArgumentException(wanted + " is already a repo of project " + ownerName
                        + (owner != null && Project.PROPOSED.equals(owner.status())
                                ? ", which orange proposed from a session: activate it with orange_project_update project="
                                        + ownerName + " status=active (name= renames it)"
                                : "; move it with orange_project_update add_repo"));
            });
            if (createRepo) {
                try {
                    key = github.create(key.owner(), key.name());
                } catch (GithubRepos.GithubException e) {
                    throw new IllegalArgumentException("could not create " + key + " on GitHub: " + e.getMessage());
                }
            }
        }
        boolean created = createRepo && key != null;
        try {
            if (key != null) clone(key, created ? CLONE_ATTEMPTS : 1);
            RepoKey repo = key;
            Project project = tx.execute(s -> {
                Project p = projects.create(projectName, summary);
                if (repo != null) projects.addGithubRepo(p.id(), repo);
                if (evidence != null && !evidence.isNull()) {
                    space.setConvention(p.id(), null, "evidence", evidence, author);
                }
                return p;
            });
            log.info("project {} created{}", projectName, repo == null ? "" : " on " + repo);
            return project;
        } catch (RuntimeException e) {
            if (!created) throw e;
            // The repo is on GitHub now; asking again with create would try to make it a second time.
            String why = e instanceof IllegalArgumentException ? e.getMessage() : "orange could not record the project";
            throw new IllegalArgumentException(why + ". " + key + " now exists on GitHub: retry without create, "
                    + "with repo " + key + ".");
        }
    }

    /** What {@link #track} did: the project, and whether it was created, activated or active already. */
    public record Tracked(Project project, String outcome, String previousStatus) {
        public static final String CREATED = "created";
        public static final String ACTIVATED = "activated";
        public static final String ALREADY_ACTIVE = "already_active";

        public boolean changed() {
            return !ALREADY_ACTIVE.equals(outcome);
        }
    }

    /**
     * Tracks a repo: its project becomes active, through the usual activation path, so
     * {@code ProjectActivated} follows (and with it the evidence trial). The repo the user names is
     * {@code owner/name}, a GitHub URL, or the path of a checkout orange knows (from a session there).
     * The proposed project orange made for it is activated (a paused or archived one too); a repo orange
     * has no project for becomes one, named after the repo, once orange can read it; an active one is
     * left as it is.
     *
     * @param by who tracks it: the user, or the user through a chat
     * @throws IllegalArgumentException saying what to correct; nothing changes then
     */
    public Tracked track(String repoRef, String by) {
        return track(prepare(repoRef), by);
    }

    /**
     * What a track acts on, read and made ready outside any transaction: the repo's key (null for a
     * checkout's path, which names its project instead), and whether orange cloned the repo's mirror
     * because it had no project for it.
     */
    public record TrackTarget(String ref, RepoKey key, UUID checkoutProjectId, boolean cloned) {}

    /**
     * The first half of a track: parses the repo, and when orange has no project for it, clones its mirror
     * (slow, and so never inside a transaction). Changes nothing in the database.
     *
     * @throws IllegalArgumentException saying what to correct
     */
    public TrackTarget prepare(String repoRef) {
        String ref = repoRef == null ? "" : repoRef.strip();
        if (ref.isEmpty()) {
            throw new IllegalArgumentException("give repo: owner/name, its GitHub URL, or the path of a checkout "
                    + "orange knows");
        }
        if (ref.startsWith("/")) return new TrackTarget(ref, null, projectOfCheckout(ref).id(), false);
        RepoKey key = trackKey(ref);
        if (repos.findByKey(key).filter(r -> r.projectId() != null).isPresent()) {
            return new TrackTarget(ref, key, null, false);
        }
        clone(key, 1);
        return new TrackTarget(ref, key, null, true);
    }

    /**
     * The second half: activates the repo's project, or creates one, in one transaction (the caller's when
     * there is one). Tracks of one repo take turns on a lock of its key, and the repo is looked up again
     * under it, so two tracks of a new repo make one project.
     */
    public Tracked track(TrackTarget target, String by) {
        return tx.execute(s -> {
            if (target.checkoutProjectId() != null) {
                return activate(projects.find(target.checkoutProjectId().toString())
                        .orElseThrow(() -> new IllegalArgumentException("the project of " + target.ref() + " is gone")), by);
            }
            RepoKey key = target.key();
            dsl.execute("select pg_advisory_xact_lock(hashtext(?))", "orange-track:" + key);
            Optional<Repo> known = repos.findByKey(key).filter(r -> r.projectId() != null);
            if (known.isPresent()) {
                return activate(projects.find(known.get().projectId().toString())
                        .orElseThrow(() -> new IllegalArgumentException("the project of " + key + " is gone")), by);
            }
            if (!target.cloned()) {
                throw new IllegalArgumentException("the project of " + key + " went away meanwhile; track it again");
            }
            Project p = projects.create(projects.freeName(key.name()), null);
            projects.addGithubRepo(p.id(), key);
            log.info("{} tracked {}: new project {}", by, key, p.name());
            return new Tracked(p, Tracked.CREATED, null);
        });
    }

    /**
     * The project a track of {@code repoRef} would act on, if orange has one; empty for a repo it has none
     * for or a value that is no repo. Reads only: what the Confirm card says.
     */
    public Optional<Project> projectOf(String repoRef) {
        String ref = repoRef == null ? "" : repoRef.strip();
        if (ref.isEmpty()) return Optional.empty();
        try {
            if (ref.startsWith("/")) return Optional.of(projectOfCheckout(ref));
            return repos.findByKey(trackKey(ref)).filter(r -> r.projectId() != null)
                    .flatMap(r -> projects.find(r.projectId().toString()));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private Tracked activate(Project p, String by) {
        if (Project.ACTIVE.equals(p.status())) return new Tracked(p, Tracked.ALREADY_ACTIVE, Project.ACTIVE);
        Project after = projects.update(p.id(), null, Project.ACTIVE, null, by);
        log.info("{} tracked project {} (was {})", by, p.name(), p.status());
        return new Tracked(after, Tracked.ACTIVATED, p.status());
    }

    /** The one project of the checkouts at {@code path}, on any node. */
    private Project projectOfCheckout(String path) {
        String root = path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        List<UUID> ids = projectRepos.findReposByRoot(root).stream().map(ProjectRepo::projectId).distinct().toList();
        if (ids.isEmpty()) {
            throw new IllegalArgumentException("orange knows no checkout at " + root + ": give the repo's owner/name "
                    + "or its GitHub URL (or start a Claude Code session there first)");
        }
        if (ids.size() > 1) {
            throw new IllegalArgumentException("checkouts at " + root + " on several machines are in different "
                    + "projects: give the repo's owner/name");
        }
        return projects.find(ids.getFirst().toString())
                .orElseThrow(() -> new IllegalArgumentException("the project of " + root + " is gone"));
    }

    /** {@code owner/name} or a GitHub URL as the repo's key. */
    private RepoKey trackKey(String ref) {
        String why = "\"" + ref + "\" is not a GitHub repo: give owner/name, a GitHub URL, or the absolute path of "
                + "a checkout orange knows";
        if (ref.contains("://") || ref.startsWith("git@")) {
            return RepoKey.parse(ref, repoProps.githubUrl()).orElseThrow(() -> new IllegalArgumentException(why));
        }
        try {
            return RepoKey.of(ref);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(why);
        }
    }

    private RepoKey key(String projectName, String ref, boolean createRepo) {
        if (ref.contains("/")) return RepoKey.of(ref);
        if (!createRepo) {
            if (ref.isEmpty()) return null;
            throw new IllegalArgumentException("repo is owner/name, not \"" + ref
                    + "\" (or pass create: true to make a new repo of that name)");
        }
        List<String> owners = repoProps.owners();
        if (owners.size() != 1) {
            throw new IllegalArgumentException(owners.isEmpty()
                    ? "orange has no GitHub token (ORANGE_GITHUB_TOKENS), so it cannot create a repo"
                    : "orange has tokens for " + owners.size() + " owners: give repo as owner/name");
        }
        String repoName = ref.isEmpty() ? projectName : ref;
        try {
            return new RepoKey(owners.getFirst(), repoName);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("\"" + repoName + "\" is not a GitHub repo name: give repo, "
                    + "letters, digits, '.', '-' and '_' only");
        }
    }

    private void clone(RepoKey key, int attempts) {
        for (int attempt = 1; ; attempt++) {
            try {
                mirrors.ensure(key);
                return;
            } catch (GitException e) {
                if (attempt >= attempts) {
                    throw new IllegalArgumentException("orange cannot read " + key + " from GitHub: " + lastLine(e.output())
                            + "; check the name, and that the token for " + key.owner() + " can read it");
                }
                try {
                    Thread.sleep(CLONE_RETRY.toMillis());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalArgumentException("interrupted while cloning " + key);
                }
            }
        }
    }

    private static void checkEvidence(JsonNode evidence) {
        List<EvidenceProperties.Command> commands = EvidenceCommands.parse(evidence);
        if (commands.isEmpty() || commands.stream().anyMatch(c -> c.command().isBlank())) {
            throw new IllegalArgumentException("evidence is a list of shell commands, none of them blank, such as "
                    + "[\"./gradlew test\"]; leave it out for none");
        }
    }

    private static String lastLine(String output) {
        if (output == null || output.isBlank()) return "git could not clone it";
        List<String> lines = output.strip().lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
        String last = lines.isEmpty() ? "git could not clone it" : lines.getLast();
        return last.length() <= 300 ? last : last.substring(0, 300) + "…";
    }
}
