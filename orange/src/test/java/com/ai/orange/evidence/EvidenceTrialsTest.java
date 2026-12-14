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
    void exit127NamesTheFragment() {
        assertThat(EvidenceTrials.EXIT_127)
                .isEqualTo("the image lacks this tool: add it in .orange/worker.Dockerfile, or set worker-image");
        String tail = EvidenceTrials.failedTail(new com.ai.orange.run.EvidenceGap("tests", "pnpm test", 127,
                "sh: pnpm: not found"));
        assertThat(tail).startsWith("$ pnpm test  (exit 127: the image lacks this tool: add it in "
                + ".orange/worker.Dockerfile, or set worker-image)").contains("pnpm: not found");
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

    static final String NO_DOCKER = "org.testcontainers.DockerClientFactory: Could not find a valid Docker environment";

    @Test
    void dockerShapedFailureSuggestsEvidenceDocker(@org.junit.jupiter.api.io.TempDir java.nio.file.Path repo)
            throws Exception {
        java.nio.file.Files.createDirectories(repo.resolve("orange"));
        java.nio.file.Files.writeString(repo.resolve("orange/build.gradle.kts"),
                "dependencies { testImplementation(\"org.testcontainers:postgresql\") }\n");
        assertThat(EvidenceTrials.dockerHint("FAILED\n" + NO_DOCKER + "\n", repo))
                .contains("these tests need Docker; set evidence-docker to true to run them under sysbox");
        assertThat(EvidenceTrials.dockerHint("sh: docker: not found", repo)).contains(EvidenceTrials.DOCKER_HINT);
        assertThat(EvidenceTrials.dockerHint("1 test failed: expected 2", repo)).as("not Docker-shaped").isEmpty();

        java.nio.file.Path compose = java.nio.file.Files.createTempDirectory("compose");
        java.nio.file.Files.writeString(compose.resolve("Makefile"), "test:\n\tdocker-compose up -d && pytest\n");
        assertThat(EvidenceTrials.dockerHint("sh: docker: not found", compose)).contains(EvidenceTrials.DOCKER_HINT);
    }

    @Test
    void dockerShapedWithoutTestcontainersSaysNothing(@org.junit.jupiter.api.io.TempDir java.nio.file.Path repo)
            throws Exception {
        java.nio.file.Files.writeString(repo.resolve("build.gradle.kts"), "dependencies { testImplementation(\"junit\") }\n");
        assertThat(EvidenceTrials.dockerHint(NO_DOCKER, repo)).isEmpty();
        // A link is never followed, even to a file that names it.
        java.nio.file.Path outside = java.nio.file.Files.createTempFile("pom", ".xml");
        java.nio.file.Files.writeString(outside, "<artifactId>testcontainers</artifactId>");
        java.nio.file.Files.createSymbolicLink(repo.resolve("pom.xml"), outside);
        assertThat(EvidenceTrials.dockerHint(NO_DOCKER, repo)).isEmpty();
        assertThat(EvidenceTrials.dockerHint(NO_DOCKER, null)).isEmpty();
    }
}
