package com.ai.orange.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.project.Project;
import org.junit.jupiter.api.Test;

/** Who gets a trial of the commands orange detected (inbox spec §5.2): the rule table on its own. */
class EvidenceTrialsTest {

    static EvidenceTrials.Facts eligible() {
        return new EvidenceTrials.Facts(true, Project.ACTIVE, false, false);
    }

    @Test
    void eligibleWhenNothingStandsInTheWay() {
        assertThat(EvidenceTrials.whyNot(eligible())).isEmpty();
    }

    @Test
    void notEligibleInProcessMode() {
        assertThat(EvidenceTrials.whyNot(new EvidenceTrials.Facts(false, Project.ACTIVE, false, false)))
                .hasValueSatisfying(w -> assertThat(w).contains("container"));
    }

    @Test
    void notEligibleWhenUserDroppedEvidence() {
        assertThat(EvidenceTrials.whyNot(new EvidenceTrials.Facts(true, Project.ACTIVE, false, true)))
                .hasValueSatisfying(w -> assertThat(w).contains("dropped"));
    }

    @Test
    void notEligibleWhenInForce() {
        assertThat(EvidenceTrials.whyNot(new EvidenceTrials.Facts(true, Project.ACTIVE, true, false)))
                .hasValueSatisfying(w -> assertThat(w).contains("in force"));
    }

    @Test
    void notEligibleUnlessActive() {
        assertThat(EvidenceTrials.whyNot(new EvidenceTrials.Facts(true, Project.ARCHIVED, false, false))).isPresent();
        assertThat(EvidenceTrials.whyNot(new EvidenceTrials.Facts(true, Project.PROPOSED, false, false))).isPresent();
        assertThat(EvidenceTrials.whyNot(new EvidenceTrials.Facts(true, Project.PAUSED, false, false))).isPresent();
    }

    @Test
    void aTrialDockerCouldNotStartSaysSo() {
        assertThat(EvidenceTrials.unavailable("container_unavailable")).contains("docker could not start")
                .endsWith("(container_unavailable)");
        assertThat(EvidenceTrials.unavailable(null)).contains("without a result");
    }

    @Test
    void theShortHeadIsSevenCharacters() {
        assertThat(EvidenceTrials.shortSha("0123456789abcdef")).isEqualTo("0123456");
        assertThat(EvidenceTrials.shortSha("abc")).isEqualTo("abc");
    }

    @Test
    void exit127SaysTheWorkerImageLacksTheTool() {
        String tail = EvidenceTrials.failedTail(new com.ai.orange.run.EvidenceGap("tests", "pnpm test", 127,
                "sh: pnpm: not found"));
        assertThat(tail).startsWith("$ pnpm test  (exit 127: the worker image lacks this tool; build it with "
                + "worker/build.sh --base <an image that has it>)").contains("pnpm: not found");
        assertThat(EvidenceTrials.failedTail(new com.ai.orange.run.EvidenceGap("tests", "make test", 2, "x")))
                .startsWith("$ make test  (exit 2)\n");
    }

    @Test
    void runsThatOnlyStoppedAreRetriedWithoutTellingTheUser() {
        assertThat(EvidenceTrials.retried("coordinator_restart")).isTrue();
        assertThat(EvidenceTrials.retried("lease_expired")).isTrue();
        assertThat(EvidenceTrials.retried("cancelled")).isTrue();
        assertThat(EvidenceTrials.retried("container_unavailable")).isFalse();
        assertThat(EvidenceTrials.retried(null)).isFalse();
    }
}
