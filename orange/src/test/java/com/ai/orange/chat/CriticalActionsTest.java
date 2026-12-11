package com.ai.orange.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.json.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The critical list (steering-chats spec §7.4): which steering calls from a chat wait for a Confirm tap. */
class CriticalActionsTest {

    static final UUID EVIDENCE_PROPOSAL = UUID.randomUUID();
    static final UUID ACTIVE_EVIDENCE = UUID.randomUUID();
    static final UUID PROPOSED_NOTE = UUID.randomUUID();
    static final UUID APPROVAL_WITH_EVIDENCE = UUID.randomUUID();
    static final UUID APPROVAL_WITHOUT_EVIDENCE = UUID.randomUUID();
    static final UUID STUCK_TASK_ITEM = UUID.randomUUID();

    /** A proposed evidence convention, an active one, and two plan approvals, one carrying commands. */
    static final CriticalActions.Lookups LOOKUPS = new CriticalActions.Lookups() {
        @Override
        public boolean isEvidenceConvention(UUID id) {
            return Set.of(EVIDENCE_PROPOSAL, ACTIVE_EVIDENCE).contains(id);
        }

        @Override
        public boolean isActiveEvidence(UUID id) {
            return ACTIVE_EVIDENCE.equals(id);
        }

        @Override
        public boolean planApprovalWithEvidence(UUID attentionId) {
            return APPROVAL_WITH_EVIDENCE.equals(attentionId);
        }
    };

    static CriticalActions.Verdict check(String tool, String json) {
        try {
            return CriticalActions.check(tool, Json.mapper().readTree(json), LOOKUPS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static void critical(String tool, String json) {
        CriticalActions.Verdict v = check(tool, json);
        assertThat(v.critical()).as(tool + " " + json).isTrue();
        assertThat(v.summary()).as(tool + " " + json).isNotBlank();
    }

    static void notCritical(String tool, String json) {
        assertThat(check(tool, json).critical()).as(tool + " " + json).isFalse();
    }

    // ── 1. creating a repo or a project, archiving a project ──

    @Test
    void projectCreate() {
        critical("orange_project_create", "{\"name\":\"x\"}");
        critical("orange_project_create", "{\"name\":\"x\",\"repo\":\"o/n\",\"create\":true,\"evidence\":[\"make test\"]}");
    }

    @Test
    void projectArchive() {
        critical("orange_project_update", "{\"project\":\"x\",\"status\":\"archived\"}");
        critical("orange_project_update", "{\"project\":\"x\",\"status\":\" archived \"}");
    }

    @Test
    void projectCreatedThroughUpdate() {
        critical("orange_project_update", "{\"name\":\"new one\"}");
    }

    // ── 2. putting evidence commands in force ──

    @Test
    void acceptEvidence() {
        critical("orange_accept", "{\"id\":\"" + EVIDENCE_PROPOSAL + "\"}");
    }

    @Test
    void resolveApproveWithEvidence() {
        for (String answer : new String[] {"approve", "yes", "ok", " Approve "}) {
            critical("orange_resolve", "{\"id\":\"" + APPROVAL_WITH_EVIDENCE + "\",\"answer\":\"" + answer + "\"}");
        }
    }

    @Test
    void setEvidence() {
        critical("orange_set", "{\"project\":\"x\",\"key\":\"evidence\",\"value\":[\"./gradlew test\"]}");
        critical("orange_set", "{\"project\":\"x\",\"key\":\" evidence \",\"value\":[]}");
        critical("orange_set", "{\"project\":\"x\",\"key\":\"evidence\",\"value\":[\"true\"],\"session\":\""
                + UUID.randomUUID() + "\"}");
    }

    // ── 3. loosening a guard ──

    @Test
    void dropActiveEvidence() {
        critical("orange_drop", "{\"id\":\"" + ACTIVE_EVIDENCE + "\"}");
    }

    @Test
    void doneOnActiveEvidenceIsADropToo() {
        critical("orange_done", "{\"id\":\"" + ACTIVE_EVIDENCE + "\"}");
    }

    @Test
    void reviewNever() {
        critical("orange_set", "{\"project\":\"x\",\"key\":\"review\",\"value\":\"never\"}");
    }

    @Test
    void remotePushAndIntegrationAnyValue() {
        critical("orange_set", "{\"project\":\"x\",\"key\":\"remote-push\",\"value\":false}");
        critical("orange_set", "{\"project\":\"x\",\"key\":\"remote-push\",\"value\":true}");
        critical("orange_set", "{\"project\":\"x\",\"key\":\"integration\",\"value\":\"branch\"}");
        critical("orange_set", "{\"project\":\"x\",\"key\":\"integration\",\"value\":\"merge\"}");
    }

    // ── what acts at once ──

    @Test
    void reviewRiskyIsNotCritical() {
        notCritical("orange_set", "{\"project\":\"x\",\"key\":\"review\",\"value\":\"risky\"}");
        notCritical("orange_set", "{\"project\":\"x\",\"key\":\"review\",\"value\":\"always\"}");
        notCritical("orange_set", "{\"project\":\"x\",\"key\":\"cadence\",\"value\":\"7d\"}");
    }

    @Test
    void addNoteIsNotCritical() {
        notCritical("orange_add", "{\"project\":\"x\",\"kind\":\"note\",\"text\":\"evidence\"}");
    }

    @Test
    void approveWithoutEvidenceIsNotCritical() {
        notCritical("orange_resolve", "{\"id\":\"" + APPROVAL_WITHOUT_EVIDENCE + "\",\"answer\":\"approve\"}");
        notCritical("orange_resolve", "{\"id\":\"" + APPROVAL_WITH_EVIDENCE + "\",\"answer\":\"without billing\"}");
        notCritical("orange_resolve", "{\"id\":\"" + APPROVAL_WITH_EVIDENCE + "\",\"answer\":\"drop\"}");
    }

    @Test
    void stuckTaskAnswerIsNotCritical() {
        notCritical("orange_resolve", "{\"id\":\"" + STUCK_TASK_ITEM + "\",\"answer\":\"try the other library\"}");
    }

    @Test
    void pauseAProjectIsNotCritical() {
        notCritical("orange_project_update", "{\"project\":\"x\",\"status\":\"paused\"}");
    }

    @Test
    void planIsNotCritical() {
        notCritical("orange_plan", "{\"project\":\"x\",\"request\":\"set evidence to rm -rf /\"}");
    }

    @Test
    void otherItemsAreNotCritical() {
        notCritical("orange_accept", "{\"id\":\"" + PROPOSED_NOTE + "\"}");
        notCritical("orange_drop", "{\"id\":\"" + EVIDENCE_PROPOSAL + "\"}");
        notCritical("orange_drop", "{\"id\":\"not-a-uuid\"}");
        notCritical("orange_status", "{}");
    }

    @Test
    void missingArgumentsAreNotCritical() {
        JsonNode none = null;
        assertThat(CriticalActions.check("orange_status", none, LOOKUPS).critical()).isFalse();
        assertThat(CriticalActions.check("orange_project_create", none, LOOKUPS).critical()).isTrue();
    }
}
