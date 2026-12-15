package com.ai.orange.project;

import com.ai.orange.images.ImageDetector;
import com.ai.orange.json.Json;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jooq.JSONB;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A project's space: goals, milestones, conventions, decisions, notes and questions. Content is
 * never edited in place; a change inserts a new item that supersedes the old one, so the space
 * keeps its history. Agents only propose (spec decision 1): their items start {@code proposed}.
 */
@Service
public class SpaceService {

    private final SpaceRepository items;
    private final ProjectRepository projects;
    private final ProjectEvents events;

    public SpaceService(SpaceRepository items, ProjectRepository projects, ProjectEvents events) {
        this.items = items;
        this.projects = projects;
        this.events = events;
    }

    /** One writer per project at a time: two changes to the same item or key must not both win. */
    private void lock(UUID projectId) {
        if (!projects.lock(projectId)) throw new IllegalArgumentException("no such project: " + projectId);
    }

    /** Who wrote an item: {@code user}, {@code orange}, or {@code agent} with the run or session it came from. */
    public record Author(String kind, String ref) {
        public static final Author USER = new Author(SpaceItem.USER, null);
        public static final Author ORANGE = new Author(SpaceItem.ORANGE, null);

        public Author {
            if (!SpaceItem.AUTHORS.contains(kind)) throw new IllegalArgumentException("unknown author kind: " + kind);
        }

        public static Author agent(String ref) {
            return new Author(SpaceItem.AGENT, ref);
        }

        String initialStatus() {
            return SpaceItem.AGENT.equals(kind) ? SpaceItem.PROPOSED : SpaceItem.ACTIVE;
        }
    }

    /**
     * Adds a goal, milestone, decision, note or question. With {@code supersedes}, the new item
     * replaces that one (which must be in the same project and still current).
     */
    @Transactional
    public SpaceItem add(UUID projectId, String kind, String text, Author author, OffsetDateTime dueAt,
                         UUID sessionId, UUID supersedes) {
        if (!SpaceItem.KINDS.contains(kind) || SpaceItem.CONVENTION.equals(kind)) {
            throw new IllegalArgumentException("kind must be goal, milestone, decision, note or question");
        }
        if (text == null || text.isBlank()) throw new IllegalArgumentException("text must not be blank");
        if (dueAt != null && !SpaceItem.MILESTONE.equals(kind)) {
            throw new IllegalArgumentException("only a milestone has a due date");
        }
        lock(projectId);
        String status = author.initialStatus();
        if (supersedes != null) supersede(projectId, supersedes, kind, status);
        ObjectNode body = Json.mapper().createObjectNode().put("text", text.strip());
        return items.insert(projectId, sessionId, kind, null, JSONB.valueOf(body.toString()), status, author.kind(),
                author.ref(), dueAt, supersedes);
    }

    /**
     * Sets a convention for the project, or for one session when {@code sessionId} is given. The
     * value it had is superseded. An agent's value is only proposed and changes nothing yet.
     */
    @Transactional
    public SpaceItem setConvention(UUID projectId, UUID sessionId, String key, JsonNode value, Author author) {
        if (key == null || key.isBlank()) throw new IllegalArgumentException("a convention needs a key");
        if (value == null || value.isNull() || value.isMissingNode()) {
            throw new IllegalArgumentException("a convention needs a value");
        }
        if (Conventions.GLOBAL_ONLY.contains(key.strip())) {
            throw new IllegalArgumentException(key.strip() + " is global only: set it under orange.conventions");
        }
        refuseBadValue(key.strip(), value);
        lock(projectId);
        String status = author.initialStatus();
        UUID supersedes = null;
        if (SpaceItem.ACTIVE.equals(status)) {
            Optional<SpaceItem> current = items.activeConvention(projectId, sessionId, key.strip());
            if (current.isPresent()) {
                supersedes = current.get().id();
                items.setStatus(supersedes, Set.of(SpaceItem.ACTIVE), SpaceItem.SUPERSEDED);
            }
        }
        ObjectNode body = Json.mapper().createObjectNode();
        body.set("value", value);
        SpaceItem set = items.insert(projectId, sessionId, SpaceItem.CONVENTION, key.strip(),
                JSONB.valueOf(body.toString()), status, author.kind(), author.ref(), null, supersedes);
        if (SpaceItem.ACTIVE.equals(status)) events.conventionChanged(projectId, set.key());
        return set;
    }

    /**
     * orange's own suggestion for a convention (the evidence commands it detected, say). It is
     * only proposed: nothing changes until the user accepts it. Returns the proposal already
     * waiting for this key when there is one, so the same guess is not filed twice.
     */
    @Transactional
    public SpaceItem proposeConvention(UUID projectId, String key, JsonNode value) {
        lock(projectId);
        Optional<SpaceItem> waiting = items.find(projectId, Set.of(SpaceItem.PROPOSED)).stream()
                .filter(i -> SpaceItem.CONVENTION.equals(i.kind()) && key.equals(i.key()) && i.sessionId() == null)
                .findFirst();
        if (waiting.isPresent()) return waiting.get();
        ObjectNode body = Json.mapper().createObjectNode();
        body.set("value", value);
        return items.insert(projectId, null, SpaceItem.CONVENTION, key, JSONB.valueOf(body.toString()),
                SpaceItem.PROPOSED, SpaceItem.ORANGE, null, null, null);
    }

    /**
     * A value no convention of its key can hold: a {@code worker-image} must be an image reference or
     * {@code default} ({@link ImageDetector#validConvention}), so a run never starts from what it refuses.
     *
     * @throws IllegalArgumentException saying why
     */
    static void refuseBadValue(String key, JsonNode value) {
        if (WorkConventions.SELF_DEPLOY.equals(key)) {
            String v = value != null && value.isTextual() ? value.asText().strip() : "";
            if (!java.util.Set.of("auto", "ask", "off").contains(v)) {
                throw new IllegalArgumentException("self-deploy must be auto, ask or off");
            }
            return;
        }
        if (!WorkConventions.WORKER_IMAGE.equals(key)) return;
        if (value == null || !value.isTextual()) {
            throw new IllegalArgumentException("worker-image must be an image reference (such as \"node:22\") or "
                    + "\"default\"");
        }
        ImageDetector.validConvention(value.asText().strip()).ifPresent(why -> {
            throw new IllegalArgumentException("worker-image refused: " + why);
        });
    }

    /** Makes a proposal active. A proposed convention replaces the active value of its key. */
    @Transactional
    public SpaceItem accept(UUID id) {
        SpaceItem found = items.findById(id).orElseThrow(() -> new IllegalArgumentException("no such item: " + id));
        lock(found.projectId());
        SpaceItem item = items.findById(id).orElseThrow();
        if (!SpaceItem.PROPOSED.equals(item.status())) {
            throw new IllegalArgumentException("only a proposal can be accepted; this item is " + item.status());
        }
        if (SpaceItem.CONVENTION.equals(item.kind())) {
            refuseBadValue(item.key(), Conventions.value(item));
            items.activeConvention(item.projectId(), item.sessionId(), item.key())
                    .ifPresent(old -> items.setStatus(old.id(), Set.of(SpaceItem.ACTIVE), SpaceItem.SUPERSEDED));
        } else if (item.supersedesId() != null
                && !items.setStatus(item.supersedesId(), Set.of(SpaceItem.ACTIVE), SpaceItem.SUPERSEDED)) {
            // Something else replaced or dropped it since this was proposed; accepting would leave two answers.
            throw new IllegalArgumentException("the item this proposal replaces is no longer active; drop the "
                    + "proposal, or propose against the current item");
        }
        items.setStatus(id, Set.of(SpaceItem.PROPOSED), SpaceItem.ACTIVE);
        if (SpaceItem.CONVENTION.equals(item.kind())) events.conventionChanged(item.projectId(), item.key());
        return items.findById(id).orElseThrow();
    }

    /**
     * Undoes a convention the user set (an audit log entry's undo): {@code itemId} must still be the value
     * in force, else it changed since and nothing happens. The value before it comes back as a new item
     * that supersedes it; with none before, it is dropped and the scope falls back to the next one.
     *
     * @throws IllegalArgumentException saying why it cannot be undone
     */
    @Transactional
    public SpaceItem revertConvention(UUID itemId, JsonNode previous, Author author) {
        SpaceItem found = items.findById(itemId).orElseThrow(() -> new IllegalArgumentException("the value is gone"));
        lock(found.projectId());
        SpaceItem item = items.findById(itemId).orElseThrow();
        if (!SpaceItem.CONVENTION.equals(item.kind()) || !SpaceItem.ACTIVE.equals(item.status())) {
            throw new IllegalArgumentException("it changed since: the value it set is " + item.status() + " now");
        }
        if (previous == null || previous.isNull() || previous.isMissingNode()) {
            items.setStatus(itemId, Set.of(SpaceItem.ACTIVE), SpaceItem.DROPPED);
            events.conventionChanged(item.projectId(), item.key());
            return items.findById(itemId).orElseThrow();
        }
        return setConvention(item.projectId(), item.sessionId(), item.key(), previous, author);
    }

    /** Drops a proposal or an active item. */
    @Transactional
    public SpaceItem drop(UUID id) {
        return move(id, SpaceItem.DROPPED);
    }

    /** Marks an active goal, milestone or question as done. */
    @Transactional
    public SpaceItem done(UUID id) {
        return move(id, SpaceItem.DONE);
    }

    private SpaceItem move(UUID id, String to) {
        SpaceItem item = items.findById(id).orElseThrow(() -> new IllegalArgumentException("no such item: " + id));
        Set<String> from = SpaceItem.DONE.equals(to) ? Set.of(SpaceItem.ACTIVE)
                : Set.of(SpaceItem.ACTIVE, SpaceItem.PROPOSED);
        if (!items.setStatus(id, from, to)) {
            throw new IllegalArgumentException("this item is " + item.status() + " and cannot become " + to);
        }
        // A value in force went: the next scope's applies now. A dropped proposal changed nothing.
        if (SpaceItem.CONVENTION.equals(item.kind()) && SpaceItem.ACTIVE.equals(item.status())) {
            events.conventionChanged(item.projectId(), item.key());
        }
        return items.findById(id).orElseThrow();
    }

    /** What is current in a project's space: active items and open proposals, oldest first. */
    public List<SpaceItem> current(UUID projectId) {
        return items.find(projectId, Set.of(SpaceItem.ACTIVE, SpaceItem.PROPOSED));
    }

    public Optional<SpaceItem> find(UUID id) {
        return items.findById(id);
    }

    private void supersede(UUID projectId, UUID oldId, String kind, String newStatus) {
        SpaceItem old = items.findById(oldId)
                .orElseThrow(() -> new IllegalArgumentException("no such item to supersede: " + oldId));
        if (!old.projectId().equals(projectId)) {
            throw new IllegalArgumentException("the superseded item belongs to another project");
        }
        if (!old.kind().equals(kind)) {
            throw new IllegalArgumentException("a " + kind + " cannot supersede a " + old.kind());
        }
        if (!SpaceItem.ACTIVE.equals(old.status())) {
            throw new IllegalArgumentException("only an active item can be superseded; that one is " + old.status());
        }
        // A proposal supersedes only once it is accepted.
        if (SpaceItem.ACTIVE.equals(newStatus)) items.setStatus(oldId, Set.of(SpaceItem.ACTIVE), SpaceItem.SUPERSEDED);
    }
}
