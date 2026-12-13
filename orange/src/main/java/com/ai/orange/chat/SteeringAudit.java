package com.ai.orange.chat;

import com.ai.orange.json.Json;
import com.ai.orange.mcp.SteeringCaller;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectCreation;
import com.ai.orange.project.ProjectRepo;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.project.ProjectService;
import com.ai.orange.project.SpaceItem;
import com.ai.orange.project.SpaceRepository;
import com.ai.orange.project.SpaceService;
import com.ai.orange.repo.Repo;
import com.ai.orange.repo.RepoKey;
import com.ai.orange.repo.RepoRepository;
import com.ai.orange.session.SessionRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The audit log of what chats change in a project's setup, with undo (the user's decision on PR #45):
 * {@code orange_set base-branch}, {@code orange_set done}, {@code orange_project_update add_repo} and
 * {@code orange_track} from a chat act here, whether the user typed the command or confirmed it on a card. Each call is one
 * {@code steering_audit} row, written in the transaction that acts (a call that fails is recorded too),
 * with what undoing it needs: the value in force before, the project the repo or checkout came from, or
 * the project a track made active (undo archives it).
 *
 * <p>Undo is a Java path the web app reaches, never a tool: it acts once (the row is claimed in the
 * transaction that undoes), and only while nothing changed since; otherwise it says what did.
 */
@Service
public class SteeringAudit {

    private static final Logger log = LoggerFactory.getLogger(SteeringAudit.class);

    /** What an undo did: {@code done} false with the reason when it could not. */
    public record Undo(boolean done, String message) {}

    private final SteeringAuditRepository audit;
    private final SpaceService space;
    private final SpaceRepository spaceItems;
    private final ProjectService projectService;
    private final ProjectCreation creation;
    private final ProjectRepository projects;
    private final RepoRepository repos;
    private final SessionRepository sessions;
    private final ChatRepository chats;
    private final ChatEvents events;
    private final TransactionTemplate tx;

    public SteeringAudit(SteeringAuditRepository audit, SpaceService space, SpaceRepository spaceItems,
                         ProjectService projectService, ProjectCreation creation, ProjectRepository projects,
                         RepoRepository repos, SessionRepository sessions, ChatRepository chats, ChatEvents events,
                         PlatformTransactionManager txManager) {
        this.creation = creation;
        this.audit = audit;
        this.space = space;
        this.spaceItems = spaceItems;
        this.projectService = projectService;
        this.projects = projects;
        this.repos = repos;
        this.sessions = sessions;
        this.chats = chats;
        this.events = events;
        this.tx = new TransactionTemplate(txManager);
    }

    /** What one audited act did, and what undoing it needs (null: nothing changed). */
    private record Acted<T>(T value, String result, JsonNode undo) {}

    /** Sets a convention for a chat, and records it. */
    public SpaceItem setConvention(SteeringCaller caller, String tool, JsonNode args, String summary, UUID projectId,
                                   UUID sessionId, String key, JsonNode value, SpaceService.Author author) {
        return record(caller, tool, args, summary, () -> {
            SpaceItem set = space.setConvention(projectId, sessionId, key, value, author);
            // The value before is the item this one superseded, read under the project lock setConvention took:
            // a concurrent set cannot slip in between.
            Optional<SpaceItem> before = set.supersedesId() == null ? Optional.empty()
                    : spaceItems.findById(set.supersedesId());
            JsonNode previous = before.map(SteeringAudit::conventionValue).orElse(NullNode.getInstance());
            if (previous.isMissingNode()) {
                // The value before cannot be read, so it cannot be put back: no undo rather than a wrong one.
                return new Acted<>(set, "set " + key.strip() + " (" + set.id() + "); the value before could not be "
                        + "read, so this cannot be undone here", null);
            }
            ObjectNode undo = Json.mapper().createObjectNode().put("kind", "convention")
                    .put("item_id", set.id().toString());
            undo.set("previous", previous);
            return new Acted<>(set, "set " + key.strip() + " (" + set.id() + ")", undo);
        });
    }

    /** Attaches a GitHub repo ({@code owner/name}) to a project for a chat, and records it. */
    public Repo addGithubRepo(SteeringCaller caller, String tool, JsonNode args, String summary, UUID projectId,
                              String repo) {
        return record(caller, tool, args, summary, () -> {
            RepoKey key = RepoKey.of(repo);
            Optional<Repo> before = repos.findByKey(key);
            Repo added = projectService.addGithubRepo(projectId, key);
            if (before.isPresent() && before.get().projectId().equals(projectId)) {
                return new Acted<>(added, key + " was already a repo of the project", null);
            }
            ObjectNode undo = Json.mapper().createObjectNode().put("kind", "github_repo")
                    .put("repo_id", added.id().toString()).put("key", key.toString())
                    .put("project_id", projectId.toString());
            undo.put("previous_project_id", before.map(r -> r.projectId().toString()).orElse(null));
            return new Acted<>(added, before.isPresent() ? "moved " + key + " here" : "attached " + key, undo);
        });
    }

    /** Attaches a checkout (a path on a node) to a project for a chat, and records it. */
    public ProjectRepo addCheckout(SteeringCaller caller, String tool, JsonNode args, String summary, UUID projectId,
                                   String nodeId, String repoRoot) {
        return record(caller, tool, args, summary, () -> {
            String node = nodeId == null || nodeId.isBlank() ? "local" : nodeId.strip();
            Optional<ProjectRepo> before = projects.findRepo(node, repoRoot.strip());
            ProjectRepo checkout = projectService.addRepo(projectId, node, repoRoot);
            if (before.isPresent() && before.get().projectId().equals(projectId)) {
                return new Acted<>(checkout, "the checkout was already the project's", null);
            }
            ObjectNode undo = Json.mapper().createObjectNode().put("kind", "checkout")
                    .put("checkout_id", checkout.id().toString()).put("node", node)
                    .put("root", checkout.repoRoot()).put("project_id", projectId.toString());
            undo.put("previous_project_id", before.map(r -> r.projectId().toString()).orElse(null));
            return new Acted<>(checkout, "attached the checkout " + checkout.repoRoot(), undo);
        });
    }

    /**
     * Tracks a repo for a chat ({@link ProjectCreation#track}), and records it. The repo is read and, when
     * new, cloned before the audited transaction opens; undo puts the project's status before back (a
     * project the track created is archived).
     */
    public ProjectCreation.Tracked track(SteeringCaller caller, String tool, JsonNode args, String summary,
                                         String repo) {
        ProjectCreation.TrackTarget target = creation.prepare(repo);
        return record(caller, tool, args, summary, () -> {
            ProjectCreation.Tracked t = creation.track(target, caller.by());
            String name = t.project().name();
            if (!t.changed()) return new Acted<>(t, name + " was already tracked", null);
            ObjectNode undo = Json.mapper().createObjectNode().put("kind", "track")
                    .put("project_id", t.project().id().toString());
            undo.put("previous_status", t.previousStatus());
            return new Acted<>(t, (ProjectCreation.Tracked.CREATED.equals(t.outcome()) ? "created and tracked "
                    : "tracked ") + name, undo);
        });
    }

    private <T> T record(SteeringCaller caller, String tool, JsonNode args, String summary, Supplier<Acted<T>> act) {
        if (caller == null || !caller.isChat()) throw new IllegalArgumentException("only a chat's call is audited");
        String provenance = caller.actionId() != null ? AuditEntry.CONFIRMED : AuditEntry.TYPED;
        AuditEntry entry;
        Acted<T> acted;
        try {
            Object[] out = tx.execute(s -> {
                Acted<T> a = act.get();
                return new Object[] {a, audit.insert(caller.chatId(), caller.runId(), caller.actionId(), tool, args,
                        summary, provenance, caller.by(), AuditEntry.DONE, a.result(), a.undo())};
            });
            @SuppressWarnings("unchecked")
            Acted<T> a = (Acted<T>) Objects.requireNonNull(out)[0];
            acted = a;
            entry = (AuditEntry) out[1];
        } catch (RuntimeException e) {
            String why = e instanceof IllegalArgumentException ? e.getMessage() : e.getClass().getSimpleName();
            try {
                AuditEntry failed = audit.insert(caller.chatId(), caller.runId(), caller.actionId(), tool, args,
                        summary, provenance, caller.by(), AuditEntry.FAILED, why, null);
                events.publish(new ChatEvents.Audit(failed));
            } catch (RuntimeException e2) {
                log.warn("chat {}: {} failed and its audit row could not be written: {}", caller.chatId(), tool,
                        e2.toString());
            }
            throw e;
        }
        log.info("chat {}: {} ({}) {}", caller.chatId(), tool, provenance, entry.result());
        events.publish(new ChatEvents.Audit(entry));
        return acted.value();
    }

    /**
     * Undoes an entry once, as {@code by}, while nothing changed since; puts a line in its chat.
     */
    public Undo undo(UUID id, String by) {
        Optional<AuditEntry> found = audit.find(id);
        if (found.isEmpty()) return new Undo(false, "no such entry");
        if (!found.get().undoable()) {
            return new Undo(false, AuditEntry.UNDONE.equals(found.get().status()) ? "this was already undone"
                    : "there is nothing to undo");
        }
        String result;
        AuditEntry entry;
        try {
            Object[] out = tx.execute(s -> {
                AuditEntry claimed = audit.claimUndo(id, by)
                        .orElseThrow(() -> new IllegalArgumentException("this was already undone"));
                String text = revert(claimed.undo());
                audit.setUndoResult(id, text);
                return new Object[] {text, claimed};
            });
            result = (String) Objects.requireNonNull(out)[0];
            entry = (AuditEntry) out[1];
        } catch (IllegalArgumentException e) {
            log.info("audit {}: could not undo: {}", id, e.getMessage());
            return new Undo(false, "could not undo: " + e.getMessage());
        } catch (DataIntegrityViolationException e) {
            log.info("audit {}: could not undo: {}", id, e.getMostSpecificCause().toString());
            return new Undo(false, "could not undo: something depends on it now (tasks were placed on the repo)");
        }
        String message = "undone: " + entry.summary() + " (" + result + ")";
        audit.find(id).ifPresent(e -> events.publish(new ChatEvents.Audit(e)));
        if (entry.chatId() != null) {
            try {
                ChatMessage line = chats.addMessage(entry.chatId(), ChatMessage.ORANGE, message, null,
                        ChatMessage.COMPLETE);
                events.publish(new ChatEvents.Message(line));
            } catch (RuntimeException e) {
                log.warn("chat {}: undo of {} done but its line could not be written: {}", entry.chatId(), id,
                        e.toString());
            }
        }
        log.info("audit {}: undone by {}: {}", id, by, result);
        return new Undo(true, message);
    }

    /** Puts back what an entry changed; says what it did. */
    private String revert(JsonNode undo) {
        String kind = undo.path("kind").asText();
        return switch (kind) {
            case "convention" -> {
                JsonNode previous = undo.get("previous");
                SpaceItem item = space.revertConvention(uuid(undo, "item_id"), previous, SpaceService.Author.USER);
                yield previous == null || previous.isNull() ? "the value is dropped; the default applies again"
                        : "the value before is back (" + item.id() + ")";
            }
            case "github_repo" -> {
                UUID repoId = uuid(undo, "repo_id");
                UUID projectId = uuid(undo, "project_id");
                Repo repo = repos.findById(repoId).orElseThrow(() -> new IllegalArgumentException("the repo is gone"));
                if (!repo.projectId().equals(projectId)) throw new IllegalArgumentException("the repo moved since");
                UUID previous = optionalUuid(undo, "previous_project_id");
                if (previous == null) {
                    if (!repos.deleteIn(repoId, projectId)) throw new IllegalArgumentException("the repo moved since");
                    yield "the repo is detached";
                }
                projects.findById(previous)
                        .orElseThrow(() -> new IllegalArgumentException("the project it came from is gone"));
                projectService.addGithubRepo(previous, RepoKey.of(undo.path("key").asText()));
                yield "the repo is back in the project it came from";
            }
            case "checkout" -> {
                UUID projectId = uuid(undo, "project_id");
                String node = undo.path("node").asText();
                String root = undo.path("root").asText();
                ProjectRepo checkout = projects.findRepo(node, root)
                        .orElseThrow(() -> new IllegalArgumentException("the checkout is gone"));
                if (!checkout.projectId().equals(projectId)) {
                    throw new IllegalArgumentException("the checkout moved since");
                }
                UUID previous = optionalUuid(undo, "previous_project_id");
                if (previous == null) {
                    if (!projects.deleteRepoIn(checkout.id(), projectId)) {
                        throw new IllegalArgumentException("the checkout moved since");
                    }
                    sessions.moveToProject(node, root, null);
                    yield "the checkout is detached";
                }
                projects.findById(previous)
                        .orElseThrow(() -> new IllegalArgumentException("the project it came from is gone"));
                projectService.addRepo(previous, node, root);
                yield "the checkout is back in the project it came from";
            }
            case "track" -> {
                UUID projectId = uuid(undo, "project_id");
                Project p = projects.findById(projectId)
                        .orElseThrow(() -> new IllegalArgumentException("the project is gone"));
                if (!Project.ACTIVE.equals(p.status())) {
                    throw new IllegalArgumentException("the project is " + p.status() + " now");
                }
                // Back to what it was; a project the track created had nothing before, so it is archived.
                JsonNode prev = undo.get("previous_status");
                String back = prev == null || prev.isNull() || !Project.STATUSES.contains(prev.asText())
                        ? Project.ARCHIVED : prev.asText();
                projectService.update(projectId, null, back, null);
                yield "the project is " + back + " again: orange stops working on it (evidence commands a trial "
                        + "put in force meanwhile stay)";
            }
            default -> throw new IllegalArgumentException("unknown undo: " + kind);
        };
    }

    private static UUID uuid(JsonNode node, String key) {
        return UUID.fromString(node.path(key).asText());
    }

    private static UUID optionalUuid(JsonNode node, String key) {
        JsonNode v = node.get(key);
        return v == null || v.isNull() ? null : UUID.fromString(v.asText());
    }

    /** A convention's value, or a missing node when its body cannot be read. */
    private static JsonNode conventionValue(SpaceItem item) {
        try {
            return item.body() == null ? MissingNode.getInstance()
                    : Json.mapper().readTree(item.body().data()).path("value");
        } catch (Exception e) {
            return MissingNode.getInstance();
        }
    }
}
