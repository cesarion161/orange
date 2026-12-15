package com.ai.orange.project;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.json.Json;
import com.ai.orange.project.SpaceService.Author;
import com.ai.orange.session.Session;
import com.ai.orange.session.SessionRepository;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The project space: items supersede instead of changing, agents only propose, conventions resolve in order. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@RecordApplicationEvents
class SpaceIT {

    @Autowired ApplicationEvents events;
    @Autowired PlatformTransactionManager txManager;

    @Autowired ProjectService projects;
    @Autowired SpaceService space;
    @Autowired Conventions conventions;
    @Autowired WorkConventions workConventions;
    @Autowired SessionRepository sessions;

    Project project() {
        return projects.create("space-" + UUID.randomUUID(), null);
    }

    static JsonNode json(String raw) throws Exception {
        return Json.mapper().readTree(raw);
    }

    @Test
    void aChangeSupersedesAndKeepsTheOldItem() {
        Project p = project();
        SpaceItem first = space.add(p.id(), SpaceItem.GOAL, "Ship v2", Author.USER, null, null, null);
        SpaceItem second = space.add(p.id(), SpaceItem.GOAL, "Ship v2 by spring", Author.USER, null, null, first.id());

        assertThat(second.supersedesId()).isEqualTo(first.id());
        assertThat(space.find(first.id()).orElseThrow().status()).isEqualTo(SpaceItem.SUPERSEDED);
        assertThat(space.current(p.id())).extracting(SpaceItem::id).containsExactly(second.id());
        assertThatThrownBy(() -> space.add(p.id(), SpaceItem.GOAL, "again", Author.USER, null, null, first.id()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("superseded");
    }

    @Test
    void anAgentOnlyProposesAndAcceptingMakesItActive() {
        Project p = project();
        SpaceItem active = space.add(p.id(), SpaceItem.DECISION, "Use Postgres", Author.USER, null, null, null);
        SpaceItem proposal = space.add(p.id(), SpaceItem.DECISION, "Use Postgres 18", Author.agent("run-1"), null, null,
                active.id());

        assertThat(proposal.status()).isEqualTo(SpaceItem.PROPOSED);
        assertThat(proposal.authorKind()).isEqualTo("agent");
        // A proposal changes nothing until it is accepted.
        assertThat(space.find(active.id()).orElseThrow().status()).isEqualTo(SpaceItem.ACTIVE);

        assertThat(space.accept(proposal.id()).status()).isEqualTo(SpaceItem.ACTIVE);
        assertThat(space.find(active.id()).orElseThrow().status()).isEqualTo(SpaceItem.SUPERSEDED);
        assertThatThrownBy(() -> space.accept(proposal.id())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aProposalCanBeDroppedAndAnActiveItemDone() {
        Project p = project();
        SpaceItem proposal = space.add(p.id(), SpaceItem.NOTE, "maybe", Author.agent("s"), null, null, null);
        assertThat(space.drop(proposal.id()).status()).isEqualTo(SpaceItem.DROPPED);
        assertThatThrownBy(() -> space.done(proposal.id())).isInstanceOf(IllegalArgumentException.class);

        SpaceItem milestone = space.add(p.id(), SpaceItem.MILESTONE, "Beta", Author.USER,
                OffsetDateTime.now().plusDays(30), null, null);
        assertThat(milestone.dueAt()).isNotNull();
        assertThat(space.done(milestone.id()).status()).isEqualTo(SpaceItem.DONE);
        assertThat(space.current(p.id())).isEmpty();
    }

    @Test
    void nothingIsMandatoryButWhatIsGivenMustMakeSense() {
        Project p = project();
        assertThat(space.add(p.id(), SpaceItem.MILESTONE, "No date", Author.USER, null, null, null).dueAt()).isNull();
        assertThatThrownBy(() -> space.add(p.id(), SpaceItem.GOAL, "dated goal", Author.USER, OffsetDateTime.now(), null,
                null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> space.add(p.id(), SpaceItem.GOAL, "  ", Author.USER, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> space.add(p.id(), SpaceItem.CONVENTION, "x", Author.USER, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void conventionsResolveSessionThenProjectThenGlobal() throws Exception {
        Project p = project();
        Session s = sessions.insert("claude-code", "space-" + UUID.randomUUID(), "local");

        // global default
        assertThat(conventions.resolve("integration", p.id(), s.id())).contains(json("\"merge\""));
        assertThat(conventions.resolve("done", null, null)).contains(json("[\"evidence\",\"integrated\"]"));
        assertThat(conventions.resolve("cadence", p.id(), s.id())).isEmpty();

        space.setConvention(p.id(), null, "integration", json("\"pr\""), Author.USER);
        assertThat(conventions.resolve("integration", p.id(), s.id())).contains(json("\"pr\""));

        space.setConvention(p.id(), s.id(), "integration", json("\"branch\""), Author.USER);
        assertThat(conventions.resolve("integration", p.id(), s.id())).contains(json("\"branch\""));
        assertThat(conventions.resolve("integration", p.id(), null)).contains(json("\"pr\""));

        // another project is untouched
        assertThat(conventions.resolve("integration", project().id(), null)).contains(json("\"merge\""));
    }

    @Test
    void settingAConventionAgainSupersedesItsValue() throws Exception {
        Project p = project();
        SpaceItem first = space.setConvention(p.id(), null, "evidence", json("[\"./gradlew test\"]"), Author.USER);
        SpaceItem second = space.setConvention(p.id(), null, "evidence", json("[\"./gradlew build\"]"), Author.USER);

        assertThat(second.supersedesId()).isEqualTo(first.id());
        assertThat(space.find(first.id()).orElseThrow().status()).isEqualTo(SpaceItem.SUPERSEDED);
        assertThat(conventions.resolve("evidence", p.id(), null)).contains(json("[\"./gradlew build\"]"));
    }

    @Test
    void anAgentsConventionTakesEffectOnlyWhenAccepted() throws Exception {
        Project p = project();
        space.setConvention(p.id(), null, "evidence", json("[\"make test\"]"), Author.USER);
        SpaceItem proposal = space.setConvention(p.id(), null, "evidence", json("[\"true\"]"), Author.agent("run-9"));

        assertThat(proposal.status()).isEqualTo(SpaceItem.PROPOSED);
        assertThat(conventions.resolve("evidence", p.id(), null)).contains(json("[\"make test\"]"));

        space.accept(proposal.id());
        assertThat(conventions.resolve("evidence", p.id(), null)).contains(json("[\"true\"]"));
    }

    @Test
    void selfDeployTakesOnlyAutoAskOrOff() throws Exception {
        Project p = project();
        for (String bad : java.util.List.of("\"yes\"", "true", "\"\"")) {
            assertThatThrownBy(() -> space.setConvention(p.id(), null, WorkConventions.SELF_DEPLOY, json(bad),
                    Author.USER)).as(bad).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("self-deploy");
        }
        space.setConvention(p.id(), null, WorkConventions.SELF_DEPLOY, json("\"auto\""), Author.USER);
        assertThat(workConventions.selfDeploy(p.id())).isEqualTo("auto");
    }

    @Test
    void aWorkerImageTheDetectorRefusesIsRefusedWhereverItIsSet() throws Exception {
        Project p = project();
        for (String bad : java.util.List.of("\"-v\"", "\"node 22\"", "\"orange-project-1234abcd:plain-x\"", "42", "\"\"")) {
            assertThatThrownBy(() -> space.setConvention(p.id(), null, WorkConventions.WORKER_IMAGE, json(bad),
                    Author.USER)).as(bad).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("worker-image");
        }
        assertThat(space.setConvention(p.id(), null, WorkConventions.WORKER_IMAGE, json("\"node:22\""), Author.USER)
                .status()).isEqualTo(SpaceItem.ACTIVE);
        // A proposal that slipped in with a refused value is not accepted either.
        SpaceItem proposal = space.proposeConvention(p.id(), WorkConventions.WORKER_IMAGE, json("\"-it\""));
        assertThatThrownBy(() -> space.accept(proposal.id())).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot start with '-'");
    }

    @Test
    void quietHoursAreGlobalOnly() throws Exception {
        Project p = project();
        assertThatThrownBy(() -> space.setConvention(p.id(), null, Conventions.QUIET_HOURS,
                json("[\"01:00\",\"02:00\"]"), Author.USER))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("global only");
        assertThat(conventions.resolve(Conventions.QUIET_HOURS, p.id(), null)).contains(json("[\"22:00\",\"08:00\"]"));
    }

    @Test
    void anItemSupersedesOnlyItsOwnKindAndOnlyOneProposalWins() throws Exception {
        Project p = project();
        SpaceItem convention = space.setConvention(p.id(), null, "integration", json("\"pr\""), Author.USER);
        assertThatThrownBy(() -> space.add(p.id(), SpaceItem.NOTE, "x", Author.USER, null, null, convention.id()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cannot supersede");
        assertThat(conventions.resolve("integration", p.id(), null)).contains(json("\"pr\""));

        SpaceItem goal = space.add(p.id(), SpaceItem.GOAL, "Ship", Author.USER, null, null, null);
        SpaceItem one = space.add(p.id(), SpaceItem.GOAL, "Ship fast", Author.agent("a"), null, null, goal.id());
        SpaceItem two = space.add(p.id(), SpaceItem.GOAL, "Ship well", Author.agent("b"), null, null, goal.id());
        space.accept(one.id());
        assertThatThrownBy(() -> space.accept(two.id())).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no longer active");
        assertThat(space.current(p.id())).filteredOn(i -> SpaceItem.ACTIVE.equals(i.status())
                && SpaceItem.GOAL.equals(i.kind())).extracting(SpaceItem::id).containsExactly(one.id());
    }

    @Test
    void concurrentSetsOfOneKeyLeaveOneValueAndNoError() throws Exception {
        Project p = project();
        java.util.List<Throwable> errors = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.List<Thread> threads = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) {
            String value = "\"v" + i + "\"";
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    space.setConvention(p.id(), null, "cadence", json(value), Author.USER);
                } catch (Throwable t) {
                    errors.add(t);
                }
            }));
        }
        for (Thread t : threads) t.join();
        assertThat(errors).isEmpty();
        assertThat(space.current(p.id())).filteredOn(i -> "cadence".equals(i.key())).hasSize(1);
    }

    @Test
    void projectNamesAreUniqueWhateverTheCase() {
        Project p = project();
        assertThatThrownBy(() -> projects.create(p.name().toUpperCase(), null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void projectNamesAreUniqueAndStatusesChecked() {
        Project p = project();
        assertThatThrownBy(() -> projects.create(p.name(), null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> projects.update(p.id(), null, "finished", null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(projects.update(p.id(), null, Project.PAUSED, "On hold").status()).isEqualTo(Project.PAUSED);
        assertThat(projects.find(p.name()).orElseThrow().summary()).isEqualTo("On hold");
        assertThat(projects.find(p.id().toString())).isPresent();
    }

    @Test
    void aConventionInForcePublishesItsChangeAfterTheCommit() throws Exception {
        Project p = project();
        java.util.function.Supplier<java.util.List<ConventionChanged>> changes = () -> events.stream(ConventionChanged.class)
                .filter(e -> e.projectId().equals(p.id())).toList();

        SpaceItem set = space.setConvention(p.id(), null, "worker-image", json("\"debian:bookworm\""), Author.USER);
        assertThat(changes.get()).containsExactly(new ConventionChanged(p.id(), "worker-image"));

        // A proposal changes nothing in force: nothing is published, until it is accepted.
        SpaceItem proposal = space.setConvention(p.id(), null, "evidence-docker", json("true"), Author.agent("run-1"));
        assertThat(changes.get()).hasSize(1);
        space.accept(proposal.id());
        assertThat(changes.get()).last().isEqualTo(new ConventionChanged(p.id(), "evidence-docker"));

        // Dropping the value in force is a change too.
        space.drop(set.id());
        assertThat(changes.get()).hasSize(3).last().isEqualTo(new ConventionChanged(p.id(), "worker-image"));

        // A rolled-back change publishes nothing.
        new TransactionTemplate(txManager).executeWithoutResult(s -> {
            try {
                space.setConvention(p.id(), null, "worker-image", json("\"default\""), Author.USER);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            s.setRollbackOnly();
        });
        assertThat(changes.get()).hasSize(3);
    }
}
