package com.ai.orange.project;

import com.ai.orange.evidence.EvidenceCommands;
import com.ai.orange.evidence.EvidenceProperties;
import com.ai.orange.run.ReviewPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The conventions that say what closing a piece of work takes (project-space spec §8): {@code done},
 * {@code integration}, {@code evidence}, {@code base-branch}, {@code remote-push} and {@code review},
 * each resolved session → project → global; and the project's own {@code worker-image},
 * {@code evidence-docker} and {@code risk-paths} (R5 spec §7).
 */
@Component
public class WorkConventions {

    public static final String DONE = "done";
    public static final String INTEGRATION = "integration";
    public static final String EVIDENCE = "evidence";
    public static final String BASE_BRANCH = "base-branch";
    public static final String REMOTE_PUSH = "remote-push";
    public static final String REVIEW = "review";
    public static final String WORKER_IMAGE = "worker-image";
    public static final String EVIDENCE_DOCKER = "evidence-docker";
    public static final String RISK_PATHS = "risk-paths";
    public static final String SELF_DEPLOY = "self-deploy";

    /** {@code done} entries orange can check. */
    public static final String COMMITTED = "committed";
    public static final String INTEGRATED = "integrated";

    /** {@code integration} values. */
    public static final String MERGE = "merge";
    public static final String BRANCH = "branch";
    public static final String ASK = "ask";
    public static final String PR = "pr";

    private final Conventions conventions;

    public WorkConventions(Conventions conventions) {
        this.conventions = conventions;
    }

    /** What closing requires; {@code evidence} and {@code integrated} when nothing says otherwise. */
    public Set<String> done(UUID projectId, UUID sessionId) {
        Optional<JsonNode> value = conventions.resolve(DONE, projectId, sessionId);
        Set<String> done = new LinkedHashSet<>();
        if (value.isEmpty()) return Set.of(EVIDENCE, INTEGRATED);
        if (value.get().isTextual()) done.add(value.get().asText());
        else value.get().forEach(v -> done.add(v.asText()));
        return done;
    }

    /** {@code merge}, {@code branch}, {@code ask} or {@code pr}. */
    public String integration(UUID projectId, UUID sessionId) {
        return conventions.resolve(INTEGRATION, projectId, sessionId).map(v -> v.asText(MERGE)).orElse(MERGE);
    }

    /** The integration target the user named, if any; the repo's own default applies otherwise. */
    public Optional<String> baseBranch(UUID projectId, UUID sessionId) {
        return conventions.resolve(BASE_BRANCH, projectId, sessionId).map(v -> v.asText("")).filter(b -> !b.isBlank());
    }

    /** Whether the base is pushed after an integration when the repo has a remote; yes unless turned off. */
    public boolean remotePush(UUID projectId, UUID sessionId) {
        return conventions.resolve(REMOTE_PUSH, projectId, sessionId).map(v -> v.asBoolean(true)).orElse(true);
    }

    /** When a diff review is part of verification: {@code never}, {@code risky} (the default) or {@code always}. */
    public ReviewPolicy.Mode review(UUID projectId, UUID sessionId) {
        return ReviewPolicy.Mode.parse(conventions.resolve(REVIEW, projectId, sessionId).orElse(null));
    }

    /**
     * The commands that are evidence for this work; none when the convention is unset.
     *
     * @throws IllegalArgumentException when the convention is not a list of commands
     */
    public List<EvidenceProperties.Command> evidence(UUID projectId, UUID sessionId) {
        return conventions.resolve(EVIDENCE, projectId, sessionId).map(EvidenceCommands::parse).orElse(List.of());
    }

    /** The project's {@code self-deploy}: {@code auto}, {@code ask} or {@code off} (the default). */
    public String selfDeploy(UUID projectId) {
        return conventions.resolve(SELF_DEPLOY, projectId, null).map(v -> v.asText("off").strip().toLowerCase(java.util.Locale.ROOT))
                .filter(v -> v.equals("auto") || v.equals("ask")).orElse("off");
    }

    /** The project's {@code worker-image}: an image reference or {@code default}; empty when unset. */
    public Optional<String> workerImage(UUID projectId) {
        return conventions.resolve(WORKER_IMAGE, projectId, null).filter(JsonNode::isTextual).map(JsonNode::asText)
                .map(String::strip).filter(v -> !v.isEmpty());
    }

    /** Whether the project's evidence runs with Docker ({@code evidence-docker: true}); no unless set. */
    public boolean evidenceDocker(UUID projectId) {
        return conventions.resolve(EVIDENCE_DOCKER, projectId, null)
                .map(v -> v.isBoolean() ? v.asBoolean() : "true".equalsIgnoreCase(v.asText("").strip()))
                .orElse(false);
    }

    /**
     * The project's {@code risk-paths}: globs that add to {@code orange.routing.risk.paths} (R5 spec §7.4). None
     * when unset or for no project.
     */
    /**
     * The project's own {@code risk-paths} in force: neither the global convention nor
     * {@code orange.routing.risk.paths}. What guards orange's own deploy under {@code auto} (R7 spec §5.2).
     */
    public List<String> ownRiskPaths(UUID projectId) {
        return conventions.projectOwn(RISK_PATHS, projectId).map(WorkConventions::riskPathList).orElse(List.of());
    }

    public List<String> riskPaths(UUID projectId) {
        if (projectId == null) return List.of();
        return conventions.resolve(RISK_PATHS, projectId, null).map(WorkConventions::riskPathList).orElse(List.of());
    }

    /** A {@code risk-paths} value as its globs: a list of strings, or one string; anything else is none. */
    public static List<String> riskPathList(JsonNode value) {
        if (value == null) return List.of();
        if (value.isTextual()) return value.asText().isBlank() ? List.of() : List.of(value.asText().strip());
        if (!value.isArray()) return List.of();
        List<String> out = new java.util.ArrayList<>();
        for (JsonNode v : value) {
            if (v.isTextual() && !v.asText().isBlank()) out.add(v.asText().strip());
        }
        return List.copyOf(out);
    }
}
