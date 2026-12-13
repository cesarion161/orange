package com.ai.orange.images;

import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.harness.container.ContainerTestSupport.containersOf;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.harness.FakeClaude;
import com.ai.orange.harness.container.ContainerTestSupport;
import com.ai.orange.images.WorkerImage.Variant;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.project.SpaceService;
import com.ai.orange.project.WorkConventions;
import com.ai.orange.repo.FakeGithub;
import com.ai.orange.repo.RepoKey;
import com.ai.orange.repo.RepoRepository;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunResult;
import com.ai.orange.run.RunStatus;
import com.ai.orange.run.RunTestSupport;
import com.ai.orange.run.RunWorkspaces;
import com.ai.orange.run.RunsProperties;
import com.fasterxml.jackson.databind.node.TextNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A build that outlasts its time is an attempt of the image, unlike a cancel: it retries after 2, 10 and 30
 * minutes and fails at the fourth. Its own class, for a build timeout of a few seconds.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class ImageBuildTimeoutIT {

    static final Path RUN_ROOT = RunTestSupport.tempDir("image-timeout-it-");
    static final FakeGithub GITHUB = new FakeGithub(RunTestSupport.tempDir("image-timeout-gh-"));
    static final Path MIRRORS = RunTestSupport.tempDir("image-timeout-mirrors-");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        FakeClaude.register(r, RUN_ROOT);
        ContainerTestSupport.register(r);
        r.add("orange.repos.root", MIRRORS::toString);
        r.add("orange.repos.github-url", GITHUB::url);
        r.add("orange.images.builder", () -> "host");
        r.add("orange.images.layer", () -> "worker-test/orange-layer.Dockerfile");
        r.add("orange.runs.heartbeat", () -> "1s");
        r.add("orange.runs.timeouts.image_build", () -> "4s");
    }

    @Autowired ImageBuilder builder;
    @Autowired WorkerImageRepository images;
    @Autowired RunRepository runs;
    @Autowired RunsProperties runsProps;
    @Autowired RunWorkspaces workspaces;
    @Autowired ProjectRepository projects;
    @Autowired RepoRepository repos;
    @Autowired SpaceService space;
    @Autowired DSLContext dsl;

    @Test
    void aBuildThatTimesOutCountsAndFailsAtTheFourth() {
        String name = UUID.randomUUID().toString().substring(0, 8);
        RepoKey key = GITHUB.create("timeout/r" + name);
        GITHUB.commit(key, "main", ImageInputs.FRAGMENT, "RUN sleep 60\n");
        String head = GITHUB.head(key, "main");
        Project p = projects.insert("timeout-" + name, Project.ACTIVE, null);
        repos.insertIfAbsent(p.id(), key, "main");
        space.setConvention(p.id(), null, WorkConventions.WORKER_IMAGE, TextNode.valueOf(ContainerTestSupport.image()),
                SpaceService.Author.USER);
        Path dir = RunTestSupport.tempDir("image-timeout-inputs-");
        ImageInputs.Inputs inputs;
        try {
            Path clone = workspaces.cloneRef(GITHUB.bare(key), "refs/heads/main", dir);
            inputs = ImageInputs.of(clone, ImageDetector.detect(clone, ContainerTestSupport.image(), List.of()),
                    Variant.PLAIN, builder.layer());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            workspaces.discard(dir);
        }
        WorkerImage image = images.ensure(p.id(), null, inputs.hash(), Variant.PLAIN, inputs.tag(p.id(), Variant.PLAIN),
                "convention", ContainerTestSupport.image(), head, List.of());

        List<Duration> waits = List.of(Duration.ofMinutes(2), Duration.ofMinutes(10), Duration.ofMinutes(30));
        for (int i = 1; i <= 4; i++) {
            UUID runId = builder.queue(p.id(), null, head, images.findById(image.id()).orElseThrow());
            assertThat(runId).as("attempt " + i + " is queued").isNotNull();
            OffsetDateTime before = OffsetDateTime.now();
            RunResult result = builder.execute(claim(runId));

            assertThat(result.reason()).isEqualTo("timeout");
            assertThat(containersOf(runId)).isEmpty();
            WorkerImage after = images.findById(image.id()).orElseThrow();
            assertThat(after.attempts()).as("attempt " + i).isEqualTo(i);
            assertThat(after.failureKind()).isEqualTo(WorkerImage.TRANSIENT);
            if (i < 4) {
                assertThat(after.status()).as("attempt " + i).isEqualTo(WorkerImage.RETRYING);
                assertThat(after.nextAttemptAt()).isBetween(before.plus(waits.get(i - 1)),
                        OffsetDateTime.now().plus(waits.get(i - 1)));
            } else {
                assertThat(after.status()).isEqualTo(WorkerImage.FAILED);
                assertThat(after.logTail()).contains("did not finish within");
            }
        }
    }

    Run claim(UUID runId) {
        OffsetDateTime now = OffsetDateTime.now();
        int claimed = dsl.update(RUNS).set(RUNS.STATUS, RunStatus.RUNNING.dbValue())
                .set(RUNS.WORKER_ID, runsProps.workerId()).set(RUNS.LEASE_EXPIRES_AT, now.plus(runsProps.leaseTtl()))
                .set(RUNS.STARTED_AT, now)
                .where(RUNS.ID.eq(runId).and(RUNS.STATUS.eq(RunStatus.QUEUED.dbValue()))).execute();
        assertThat(claimed).isEqualTo(1);
        return runs.findById(runId).orElseThrow();
    }
}
