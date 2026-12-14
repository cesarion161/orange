package com.ai.orange.evidence;

import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.images.ImageAsk;
import com.ai.orange.json.Json;
import com.ai.orange.project.Project;
import com.ai.orange.project.SpaceItem;
import com.ai.orange.project.SpaceRepository;
import com.ai.orange.project.SpaceService;
import com.ai.orange.project.WorkConventions;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * A project without evidence commands cannot have its work verified, a session's or a task's.
 * orange says so once per project and proposes what the repo suggests; the proposal is the user's
 * to accept, because these commands run their code (project-space spec decision 13). In container
 * mode orange first tries what it detected itself ({@link EvidenceTrials}, inbox spec §5.2): a trial
 * that passes puts the commands in force, one that fails or cannot run files or updates the item
 * ({@link #trialFailed}). While the project's {@code worker_image_failed} item is open, nothing is
 * filed: without an image no evidence can run, and that item already says what to fix (R5 spec §6.4).
 */
@Component
public class EvidenceAsk {

    public static final String EVIDENCE_MISSING = "evidence_missing";

    private final SpaceService space;
    private final AttentionService attention;
    private final AttentionRepository attentionItems;
    private final SpaceRepository spaceItems;
    private final ImageAsk imageAsk;

    public EvidenceAsk(SpaceService space, AttentionService attention, AttentionRepository attentionItems,
                       SpaceRepository spaceItems, ImageAsk imageAsk) {
        this.imageAsk = imageAsk;
        this.space = space;
        this.spaceItems = spaceItems;
        this.attention = attention;
        this.attentionItems = attentionItems;
    }

    public static String key(Project project) {
        return "project:" + project.id() + ":" + EVIDENCE_MISSING;
    }

    /**
     * What a trial that failed or could not run tells the user: the project's one item is filed, or
     * rewritten while it is open, with the commands, the head they ran on and the end of their output.
     * Once the user answered it, orange stays silent (a failing head is no news) until the user sets or
     * drops the project's {@code evidence} or {@code done} convention: a trial after that files one new
     * item, keyed by that change. An item orange resolved itself (its trial passed) never silences: when
     * trials resume and fail, a new item is filed, keyed by the one orange resolved.
     */
    public void trialFailed(Project project, EvidenceTrial trial) {
        trialFailed(project, trial, false);
    }

    /**
     * @param dockerHint orange detected that the tests need Docker ({@link EvidenceTrials#dockerHint}): the item says
     *                   so on a line of its own, outside the output
     */
    public void trialFailed(Project project, EvidenceTrial trial, boolean dockerHint) {
        if (project == null || trial == null || !Project.ACTIVE.equals(project.status())) return;
        if (imageAsk.open(project.id())) return;
        String commands = String.join(", ", trial.commands());
        String head = EvidenceTrials.shortSha(trial.headSha());
        StringBuilder body = new StringBuilder("orange cannot tell when work in ").append(project.name())
                .append(" is done: the project has no evidence commands, so its work is not verified or integrated.\n");
        String tail = trial.outputTail() == null ? "" : trial.outputTail().strip();
        if (EvidenceTrial.FAILED.equals(trial.result())) {
            body.append("orange tried the commands it found in the repo (").append(commands)
                    .append(") on the head of its base (").append(head).append("), in a container, and they failed:\n");
        } else {
            body.append("orange could not run its trial of the commands it found in the repo (").append(commands)
                    .append(") on the head of its base (").append(head).append("): ");
        }
        if (!tail.isEmpty()) {
            body.append(EvidenceTrial.FAILED.equals(trial.result()) ? "```\n" + tail + "\n```\n" : tail + ".\n");
        }
        if (dockerHint) body.append(EvidenceTrials.DOCKER_HINT).append(".\n");
        body.append("Set the project's commands with orange_set: key \"evidence\", value a list such as [\"")
                .append(trial.commands().isEmpty() ? "make test" : trial.commands().getFirst())
                .append("\"]. orange tries them again when the base moves.")
                .append("\nIf this project needs no checks, set its \"done\" convention to [\"committed\"] or [].");
        String title = project.name() + (EvidenceTrial.FAILED.equals(trial.result())
                ? ": the detected tests failed on the base" : ": the detected tests could not be tried");
        String dedupe = key(project);
        Optional<AttentionItem> filed = attentionItems.findByKey(dedupe);
        for (int hops = 0; filed.isPresent() && AttentionItem.RESOLVED.equals(filed.get().status()); hops++) {
            if (hops > 20) return;
            AttentionItem answered = filed.get();
            Optional<String> rearm = "orange".equals(answered.resolvedBy()) ? Optional.of(answered.id().toString())
                    : userChangeAfter(project, answered.resolvedAt());
            if (rearm.isEmpty()) return;
            dedupe = key(project) + ":" + rearm.get();
            filed = attentionItems.findByKey(dedupe);
        }
        if (filed.isPresent()) {
            attentionItems.updateText(filed.get().id(), title, body.toString());
            return;
        }
        attention.raise(EVIDENCE_MISSING, dedupe, AttentionItem.NORMAL, project.id(), null, title, body.toString());
    }

    /**
     * The newest change the user made to the project-wide {@code evidence} or {@code done} convention
     * after {@code at}, as the token that keys the next item: a value set ({@code <item id>}, by when it
     * was created) or a value dropped ({@code <item id>:dropped}, by when it changed: a drop is in place).
     */
    private Optional<String> userChangeAfter(Project project, OffsetDateTime at) {
        record Change(String token, OffsetDateTime when) {}
        return spaceItems.find(project.id(), Set.of(SpaceItem.ACTIVE, SpaceItem.SUPERSEDED, SpaceItem.DROPPED))
                .stream()
                .filter(i -> SpaceItem.CONVENTION.equals(i.kind()) && i.sessionId() == null
                        && SpaceItem.USER.equals(i.authorKind())
                        && (WorkConventions.EVIDENCE.equals(i.key()) || WorkConventions.DONE.equals(i.key())))
                .map(i -> SpaceItem.DROPPED.equals(i.status())
                        ? new Change(i.id() + ":dropped", spaceItems.updatedAt(i.id()).orElse(i.createdAt()))
                        : new Change(i.id().toString(), i.createdAt()))
                .filter(c -> at == null || c.when().isAfter(at))
                .max(Comparator.comparing(Change::when))
                .map(Change::token);
    }

    /**
     * Files the item, once per project (a user who dropped the proposal does not get it again). Only for an
     * active project: orange asks nothing about a repo the user has not tracked.
     */
    public void ask(Project project, List<String> detected) {
        if (project == null || !Project.ACTIVE.equals(project.status())) return;
        if (imageAsk.open(project.id())) return;
        if (attentionItems.findByKey(key(project)).isPresent()) return;
        StringBuilder body = new StringBuilder("orange cannot tell when work in ").append(project.name())
                .append(" is done: the project has no evidence commands, so its work is not verified or integrated.\n");
        if (detected.isEmpty()) {
            body.append("Set them with orange_set: key \"evidence\", value a list of commands such as "
                    + "[\"./gradlew test\"].");
        } else {
            ArrayNode value = Json.mapper().createArrayNode();
            detected.forEach(value::add);
            SpaceItem proposal = space.proposeConvention(project.id(), WorkConventions.EVIDENCE, value);
            body.append("From the repo, orange would run: ").append(String.join(", ", detected))
                    .append(".\nAccept that with orange_accept ").append(proposal.id())
                    .append(", or set your own with orange_set (key \"evidence\").");
        }
        body.append("\nIf this project needs no checks, set its \"done\" convention to [\"committed\"] or [].");
        attention.raise(EVIDENCE_MISSING, key(project), AttentionItem.NORMAL, project.id(), null,
                project.name() + " has no evidence commands", body.toString());
    }
}
