package com.ai.orange.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectService;
import com.ai.orange.repo.Repo;
import com.ai.orange.repo.RepoKey;
import com.ai.orange.repo.RepoRepository;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class EvidenceTrialRepositoryIT {

    @Autowired EvidenceTrialRepository trials;
    @Autowired ProjectService projects;
    @Autowired RepoRepository repos;

    private Repo newRepo() {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        Project p = projects.create("trial-" + tag, null);
        return repos.insertIfAbsent(p.id(), RepoKey.of("trial/r" + tag), "main");
    }

    @Test
    void aHeadIsTriedOnce() {
        Repo repo = newRepo();
        assertThat(trials.insert(repo.projectId(), repo.id(), "abc", List.of("make test"), null, null)).isPresent();
        assertThat(trials.insert(repo.projectId(), repo.id(), "abc", List.of("make test"), null, null)).isEmpty();
        assertThat(trials.insert(repo.projectId(), repo.id(), "def", List.of("make test"), null, null)).isPresent();
    }

    @Test
    void aHeadIsTriedOncePerImage() {
        Repo repo = newRepo();
        assertThat(trials.insert(repo.projectId(), repo.id(), "abc", List.of("x"), null, "a")).isPresent();
        assertThat(trials.insert(repo.projectId(), repo.id(), "abc", List.of("x"), null, "b")).isPresent();
        assertThat(trials.insert(repo.projectId(), repo.id(), "abc", List.of("x"), null, "a")).isEmpty();
        assertThat(trials.insert(repo.projectId(), repo.id(), "abc", List.of("x"), null, null)).isPresent();
        assertThat(trials.insert(repo.projectId(), repo.id(), "abc", List.of("x"), null, null)).isEmpty();
        assertThat(trials.findByHead(repo.projectId(), repo.id(), "abc", "b").orElseThrow().imageTag())
                .isEqualTo("b");
        assertThat(trials.findByHead(repo.projectId(), repo.id(), "abc", null).orElseThrow().imageTag()).isNull();
    }

    @Test
    void latestIsTheNewest() {
        Repo repo = newRepo();
        assertThat(trials.latest(repo.projectId(), repo.id())).isEmpty();
        trials.insert(repo.projectId(), repo.id(), "one", List.of("a", "b"), null, null);
        EvidenceTrial second = trials.insert(repo.projectId(), repo.id(), "two", List.of("c"), null, null).orElseThrow();
        assertThat(second.result()).isEqualTo("running");
        assertThat(trials.finish(second.id(), null, "passed", "ok")).isTrue();

        EvidenceTrial latest = trials.latest(repo.projectId(), repo.id()).orElseThrow();
        assertThat(latest.headSha()).isEqualTo("two");
        assertThat(latest.result()).isEqualTo("passed");
        assertThat(latest.outputTail()).isEqualTo("ok");
        assertThat(latest.commands()).containsExactly("c");
    }

    /** A stale ender never overwrites a newer result: only the trial's current run, and only while running. */
    @Test
    void finishTakesOnlyTheCurrentRunOfARunningTrial() {
        Repo repo = newRepo();
        UUID oldRun = UUID.randomUUID();
        EvidenceTrial t = trials.insert(repo.projectId(), repo.id(), "abc", List.of("make test"), null, null).orElseThrow();
        assertThat(trials.finish(t.id(), null, EvidenceTrial.UNAVAILABLE, "restart")).isTrue();
        assertThat(trials.retry(t.id(), List.of("make test"), null)).isTrue();
        // The retry carries no run in this test; an ender naming another run is stale.
        assertThat(trials.finish(t.id(), oldRun, EvidenceTrial.UNAVAILABLE, "old run")).isFalse();
        assertThat(trials.finish(t.id(), null, EvidenceTrial.PASSED, null)).isTrue();
        assertThat(trials.finish(t.id(), null, EvidenceTrial.UNAVAILABLE, "late")).as("no longer running").isFalse();
        assertThat(trials.findByHead(repo.projectId(), repo.id(), "abc", null).orElseThrow().result())
                .isEqualTo(EvidenceTrial.PASSED);
    }
}
