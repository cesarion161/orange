package com.ai.orange.evidence;

import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.json.Json;
import com.ai.orange.project.Project;
import com.ai.orange.project.SpaceItem;
import com.ai.orange.project.SpaceService;
import com.ai.orange.project.WorkConventions;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * A project without evidence commands cannot have its work verified, a session's or a task's.
 * orange says so once per project and proposes what the repo suggests; the proposal is the user's
 * to accept, because these commands run their code (project-space spec decision 13). In container
 * mode orange first tries what it detected itself ({@link EvidenceTrials}, inbox spec §5.2): a trial
 * that passes puts the commands in force, one that fails or cannot run files or updates the item
 * ({@link #trialFailed}).
 */
@Component
public class EvidenceAsk {

    public static final String EVIDENCE_MISSING = "evidence_missing";

    private final SpaceService space;
    private final AttentionService attention;
    private final AttentionRepository attentionItems;

    public EvidenceAsk(SpaceService space, AttentionService attention, AttentionRepository attentionItems) {
        this.space = space;
        this.attention = attention;
        this.attentionItems = attentionItems;
    }

    public static String key(Project project) {
        return "project:" + project.id() + ":" + EVIDENCE_MISSING;
    }

    /**
     * What a trial that failed or could not run tells the user: the item is filed, or the one still open
     * is rewritten, with the commands, the head they ran on and the end of their output. An item that was
     * already answered stays answered; the trial then files one of its own head.
     */
    public void trialFailed(Project project, EvidenceTrial trial) {
        if (project == null || trial == null) return;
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
        body.append("Set the project's commands with orange_set: key \"evidence\", value a list such as [\"")
                .append(trial.commands().isEmpty() ? "make test" : trial.commands().getFirst())
                .append("\"]. orange tries them again when the base moves.")
                .append("\nIf this project needs no checks, set its \"done\" convention to [\"committed\"] or [].");
        String title = project.name() + (EvidenceTrial.FAILED.equals(trial.result())
                ? ": the detected tests failed on the base" : ": the detected tests could not be tried");
        Optional<AttentionItem> filed = attentionItems.findByKey(key(project));
        if (filed.isPresent() && attentionItems.updateText(filed.get().id(), title, body.toString())) return;
        String dedupe = filed.isPresent() ? key(project) + ":" + trial.headSha() : key(project);
        attention.raise(EVIDENCE_MISSING, dedupe, AttentionItem.NORMAL, project.id(), null, title, body.toString());
    }

    /** Files the item, once per project (a user who dropped the proposal does not get it again). */
    public void ask(Project project, List<String> detected) {
        if (project == null) return;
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
