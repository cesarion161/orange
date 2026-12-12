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
        assertThat(trials.insert(repo.projectId(), repo.id(), "abc", List.of("make test"), null)).isPresent();
        assertThat(trials.insert(repo.projectId(), repo.id(), "abc", List.of("make test"), null)).isEmpty();
        assertThat(trials.insert(repo.projectId(), repo.id(), "def", List.of("make test"), null)).isPresent();
    }

    @Test
    void latestIsTheNewest() {
        Repo repo = newRepo();
        assertThat(trials.latest(repo.projectId(), repo.id())).isEmpty();
        trials.insert(repo.projectId(), repo.id(), "one", List.of("a", "b"), null);
        EvidenceTrial second = trials.insert(repo.projectId(), repo.id(), "two", List.of("c"), null).orElseThrow();
        assertThat(second.result()).isEqualTo("running");
        trials.finish(second.id(), "passed", "ok");

        EvidenceTrial latest = trials.latest(repo.projectId(), repo.id()).orElseThrow();
        assertThat(latest.headSha()).isEqualTo("two");
        assertThat(latest.result()).isEqualTo("passed");
        assertThat(latest.outputTail()).isEqualTo("ok");
        assertThat(latest.commands()).containsExactly("c");
    }
}
