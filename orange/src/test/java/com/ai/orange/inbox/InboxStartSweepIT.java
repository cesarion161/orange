package com.ai.orange.inbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectActivated;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.repo.RepoKey;
import com.ai.orange.repo.RepoRepository;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
@RecordApplicationEvents
class InboxStartSweepIT {

    @Autowired InboxStartSweep sweep;
    @Autowired AttentionRepository items;
    @Autowired ProjectRepository projects;
    @Autowired RepoRepository repos;
    @Autowired DSLContext dsl;
    @Autowired ApplicationEvents events;

    @Test
    void startSweepAppliesTheRulesOnce() {
        String tag = UUID.randomUUID().toString();
        AttentionItem idle = item(AttentionItem.SESSION_IDLE, "idle:" + tag, null, null);

        UUID staleSession = dsl.fetchOne("insert into sessions (harness, external_id, last_event_at) "
                + "values ('claude-code', ?, now() - interval '3 days') returning id", "s" + tag).get("id", UUID.class);
        AttentionItem stale = item(AttentionItem.SESSION_QUESTION, "q:" + tag, null, staleSession);

        Project onGithub = projects.insert("gh-" + tag, Project.PROPOSED, null);
        repos.insertIfAbsent(onGithub.id(), RepoKey.of("o" + tag.substring(0, 8) + "/n"), "main");
        AttentionItem proposed = item(AttentionItem.PROJECT_PROPOSED, "p:" + tag, onGithub.id(), null);

        Project local = projects.insert("local-" + tag, Project.PROPOSED, null);
        AttentionItem keep = item(AttentionItem.PROJECT_PROPOSED, "pl:" + tag, local.id(), null);

        assertThat(sweep.run()).as("items of other tests may be open too").isGreaterThanOrEqualTo(4);
        assertThat(sweep.run()).isZero();

        AttentionItem idleAfter = items.findById(idle.id()).orElseThrow();
        assertThat(idleAfter.status()).isEqualTo(AttentionItem.RESOLVED);
        assertThat(idleAfter.resolvedBy()).isEqualTo("orange");
        assertThat(idleAfter.resolution()).isEqualTo("moved to the brief");
        assertThat(items.findById(stale.id()).orElseThrow().status()).isEqualTo(AttentionItem.RESOLVED);
        // Old proposals close quietly and their projects stay proposed: the user tracks a repo, orange does not.
        for (AttentionItem closed : java.util.List.of(proposed, keep)) {
            AttentionItem after = items.findById(closed.id()).orElseThrow();
            assertThat(after.status()).isEqualTo(AttentionItem.RESOLVED);
            assertThat(after.resolvedBy()).isEqualTo("orange");
            assertThat(after.resolution()).isEqualTo(InboxStartSweep.NOT_ASKED);
            assertThat(after.rationale()).contains("/orange:track");
        }
        assertThat(projects.findById(onGithub.id()).orElseThrow().status()).isEqualTo(Project.PROPOSED);
        assertThat(projects.findById(local.id()).orElseThrow().status()).isEqualTo(Project.PROPOSED);
        assertThat(events.stream(ProjectActivated.class)).extracting(ProjectActivated::projectId)
                .doesNotContain(onGithub.id(), local.id());
    }

    private AttentionItem item(String kind, String key, UUID project, UUID session) {
        return items.insert(kind, key, AttentionItem.NORMAL, project, session, null, "t", "b", null).orElseThrow();
    }
}
