package com.ai.orange.deploy;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.deploy.DeployApproval.Decision;
import com.ai.orange.deploy.DeployApproval.Outcome;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/** The deploy approval rule (R7 spec §5.2): first match wins. */
class DeployApprovalTest {

    static final Predicate<String> GUARD = p -> p.startsWith("deploy/");
    static final String MIGRATION = "orange/src/main/resources/db/migration/V33__x.sql";

    private static Decision decide(String convention, Optional<List<String>> files) {
        return DeployApproval.decide(convention, files, GUARD, true);
    }

    @Test
    void offDeploysNothingEvenWithMigrations() {
        assertThat(decide("off", Optional.of(List.of(MIGRATION)))).isEqualTo(new Decision(Outcome.NOTHING, "off"));
        assertThat(decide("off", Optional.empty())).isEqualTo(new Decision(Outcome.NOTHING, "off"));
    }

    @Test
    void anUnreadableDiffAsks() {
        assertThat(decide("auto", Optional.empty())).isEqualTo(new Decision(Outcome.ASK, "unknown_base"));
    }

    @Test
    void aMigrationAsksBeforeTheGuard() {
        assertThat(decide("auto", Optional.of(List.of("deploy/x.sh", MIGRATION))))
                .isEqualTo(new Decision(Outcome.ASK, "migration"));
        assertThat(decide("auto", Optional.of(List.of("other/db/migration/V1__a.sql"))).reason()).isEqualTo("migration");
    }

    @Test
    void aGuardPathAsks() {
        assertThat(decide("auto", Optional.of(List.of("a.txt", "deploy/x.sh"))))
                .isEqualTo(new Decision(Outcome.ASK, "guard"));
    }

    @Test
    void askAsksForHarmlessFiles() {
        assertThat(decide("ask", Optional.of(List.of("a.txt")))).isEqualTo(new Decision(Outcome.ASK, "ask"));
    }

    @Test
    void autoDeploysHarmlessFiles() {
        assertThat(decide("auto", Optional.of(List.of("a.txt")))).isEqualTo(new Decision(Outcome.DEPLOY, "auto"));
        assertThat(decide("auto", Optional.of(List.of()))).isEqualTo(new Decision(Outcome.DEPLOY, "auto"));
    }

    @Test
    void autoWithoutRiskPathsAsksForEveryDeploy() {
        assertThat(DeployApproval.decide("auto", Optional.of(List.of("a.txt")), p -> false, false))
                .isEqualTo(new Decision(Outcome.ASK, "guard"));
        assertThat(DeployApproval.decide("auto", Optional.of(List.of()), p -> false, false))
                .isEqualTo(new Decision(Outcome.ASK, "guard"));
        // The earlier rules still name their own reason; ask stays ask; off stays off.
        assertThat(DeployApproval.decide("auto", Optional.of(List.of(MIGRATION)), p -> false, false).reason())
                .isEqualTo("migration");
        assertThat(DeployApproval.decide("ask", Optional.of(List.of("a.txt")), p -> false, false).reason())
                .isEqualTo("ask");
        assertThat(DeployApproval.decide("off", Optional.of(List.of("a.txt")), p -> false, false).outcome())
                .isEqualTo(Outcome.NOTHING);
    }

    @Test
    void theItemSaysWhenNoRiskPathsAreInForce() {
        var reasons = DeployService.reasons("auto", Optional.of(List.of("a.txt")), List.of(), List.of(), false);
        DeployText.Facts facts = new DeployText.Facts("orange", "main", "a".repeat(40), "b".repeat(40), reasons,
                List.of(), List.of(), List.of("a commit"));
        assertThat(DeployText.title(facts)).contains("no risk-paths set");
        assertThat(DeployText.body(facts)).contains("no risk-paths set: every deploy asks until they are (guard)");
        assertThat(DeployService.reasons("auto", Optional.of(List.of("a.txt")), List.of(), List.of(), true))
                .containsExactly("auto");
    }
}
