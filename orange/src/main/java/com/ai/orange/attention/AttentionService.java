package com.ai.orange.attention;

import com.ai.orange.chat.ChatInbox;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectEvents;
import com.ai.orange.project.ProjectRepository;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The attention inbox: one place for everything that wants the user. Filing is idempotent per
 * dedupe key, so a rule that fires twice for the same condition files one item.
 */
@Service
public class AttentionService {

    private static final Logger log = LoggerFactory.getLogger(AttentionService.class);

    private final AttentionRepository items;
    private final ProjectRepository projects;
    /** Through a provider: resolvers (plans, tasks) file items through this service themselves. */
    private final ObjectProvider<AttentionResolver> resolvers;
    /**
     * Through a provider as well: the chats orange opens for its own items (steering-chats spec §6.2).
     * Its hooks run in the caller's transaction and never fail the item's write.
     */
    private final ObjectProvider<ChatInbox> inbox;
    private final ProjectEvents projectEvents;

    public AttentionService(AttentionRepository items, ProjectRepository projects,
                            ObjectProvider<AttentionResolver> resolvers, ObjectProvider<ChatInbox> inbox,
                            ProjectEvents projectEvents) {
        this.projectEvents = projectEvents;
        this.items = items;
        this.projects = projects;
        this.resolvers = resolvers;
        this.inbox = inbox;
    }

    /** Files an item, or returns the one already filed under {@code dedupeKey}. */
    public AttentionItem raise(String kind, String dedupeKey, String urgency, UUID projectId, UUID sessionId,
                               String title, String body) {
        return raise(kind, dedupeKey, urgency, projectId, sessionId, title, body, null);
    }

    /** As above, with the answer orange would give ({@code proposedAnswer}) for the user to take or change. */
    public AttentionItem raise(String kind, String dedupeKey, String urgency, UUID projectId, UUID sessionId,
                               String title, String body, String proposedAnswer) {
        return raise(kind, dedupeKey, urgency, projectId, sessionId, null, title, body, proposedAnswer);
    }

    /** As above, for an item about a task ({@code taskId}), which resolves with the task's answer. */
    public AttentionItem raise(String kind, String dedupeKey, String urgency, UUID projectId, UUID sessionId,
                               UUID taskId, String title, String body, String proposedAnswer) {
        Optional<AttentionItem> created = items.insert(kind, dedupeKey, urgency, projectId, sessionId, taskId,
                title, body, proposedAnswer);
        if (created.isPresent()) {
            log.info("attention: {} {} item {} — {}", urgency, kind, created.get().id(), title);
            inbox.ifAvailable(i -> i.opened(created.get()));
            return created.get();
        }
        return items.findByKey(dedupeKey).orElseThrow();
    }

    public List<AttentionItem> list(String status, int limit) {
        return items.find(status, Math.clamp(limit, 1, 200));
    }

    public Optional<AttentionItem> find(UUID id) {
        return items.findById(id);
    }

    public boolean ack(UUID id) {
        return items.ack(id);
    }

    /**
     * The user's answer to an item. For a proposed project the answer decides its fate:
     * {@code confirm} activates it, {@code ignore} archives it. An item of a kind an
     * {@link AttentionResolver} handles (a plan, a task) goes to it first, in this transaction. A
     * resolved item stays as it is: answering it again does nothing.
     *
     * @return the resolved item; empty when there is no such item
     * @throws IllegalArgumentException when the answer is refused (a proposed project's other than confirm
     *                                  or ignore, or a resolver's); nothing is resolved then
     */
    @Transactional
    public Optional<AttentionItem> resolve(UUID id, String answer, String by) {
        return resolve(id, answer, by, null);
    }

    /**
     * As above, with why the answer was given ({@code rationale}): orange deciding an item itself keeps
     * its reasons on the item, for the user to audit (inbox spec §7).
     */
    @Transactional
    public Optional<AttentionItem> resolve(UUID id, String answer, String by, String rationale) {
        Optional<AttentionItem> found = items.findById(id);
        if (found.isEmpty()) return Optional.empty();
        if (AttentionItem.RESOLVED.equals(found.get().status())) return found;
        // Marked resolved first, with who answered and what: what the answer does (a reopen, a project's
        // fate) then sees the item as answered by them and cannot resolve it a second time under another
        // name. A refused answer throws, which rolls the mark back with everything else.
        if (!items.resolve(id, by, answer, rationale)) return items.findById(id);
        AttentionItem item = items.findById(id).orElseThrow();
        if (AttentionItem.PROJECT_PROPOSED.equals(item.kind()) && item.projectId() != null) {
            String a = answer == null ? "" : answer.strip().toLowerCase(Locale.ROOT);
            String status = switch (a) {
                case "confirm", "yes", "active" -> Project.ACTIVE;
                case "ignore", "no", "archive" -> Project.ARCHIVED;
                default -> throw new IllegalArgumentException("answer a proposed project with confirm or ignore");
            };
            projects.findById(item.projectId()).filter(p -> Project.PROPOSED.equals(p.status()))
                    .ifPresent(p -> {
                        projects.update(p.id(), p.name(), status, p.summary());
                        if (Project.ACTIVE.equals(status)) projectEvents.activated(p.id());
                    });
        }
        resolvers.orderedStream().filter(r -> r.kinds().contains(item.kind())).findFirst()
                .ifPresent(r -> r.onResolve(item, answer));
        Optional<AttentionItem> after = items.findById(id);
        after.ifPresent(this::closed);
        return after;
    }

    /** Resolves every unresolved item of a task (a reopen, a replay, a cancel); the number resolved. */
    @Transactional
    public int resolveForTask(UUID taskId, String by, String resolution) {
        return closed(items.resolveForTask(taskId, by, resolution));
    }

    /** Resolves every unresolved item of a session; the number resolved. */
    @Transactional
    public int resolveForSession(UUID sessionId, String by, String resolution) {
        return closed(items.resolveForSession(sessionId, by, resolution));
    }

    /** Resolves the item filed under {@code dedupeKey}, if it is not resolved yet; the number resolved. */
    @Transactional
    public int resolveByKey(String dedupeKey, String by, String resolution) {
        return closed(items.resolveByKey(dedupeKey, by, resolution));
    }

    /**
     * Marks an item resolved by {@code by} without acting on it: no answer is read and no resolver runs
     * (an old {@code project_proposed} item leaves its project proposed). False when it was resolved already.
     */
    @Transactional
    public boolean dismiss(UUID id, String by, String resolution, String rationale) {
        if (!items.resolve(id, by, resolution, rationale)) return false;
        items.findById(id).ifPresent(this::closed);
        return true;
    }

    /** Raises a session's open {@code normal} items of these kinds to {@code urgency}; the number raised. */
    @Transactional
    public int escalateForSession(UUID sessionId, Collection<String> kinds, String urgency) {
        List<AttentionItem> raised = items.escalateForSession(sessionId, kinds, urgency);
        raised.forEach(item -> inbox.ifAvailable(i -> i.raised(item)));
        return raised.size();
    }

    /**
     * Resolves the open items of sessions nobody has heard from for {@code staleAfter}: an item about
     * a session does not outlive it. Resolved by orange; the number resolved.
     */
    @Transactional
    public int expireStaleSessionItems(Duration staleAfter) {
        int n = 0;
        for (AttentionItem item : items.openSessionItemsOfStaleSessions(staleAfter)) {
            String since = items.sessionLastEventAt(item.sessionId()).map(OffsetDateTime::toString).orElse("a long time");
            if (items.resolve(item.id(), "orange", "stale: no word from the session since " + since)) {
                items.findById(item.id()).ifPresent(this::closed);
                n++;
            }
        }
        return n;
    }

    private int closed(List<AttentionItem> resolved) {
        resolved.forEach(this::closed);
        return resolved.size();
    }

    private void closed(AttentionItem item) {
        inbox.ifAvailable(i -> i.resolved(item));
    }
}
