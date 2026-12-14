package com.ai.orange.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.routing.RoutingProperties.Risk;
import com.ai.orange.worktree.Git;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RiskPathsTest {

    @TempDir
    Path repo;

    /** A project with orange-ai's guard paths (R5 spec §7.4). */
    static final java.util.UUID AI = java.util.UUID.randomUUID();
    static final List<String> AI_PATHS = List.of("orange/src/main/java/com/ai/orange/{harness,config,mcp,roles}/**",
            "**/RunWorkspaces.java", "**/db/migration/**", "orange/worker/**", ".orange/**", "deploy/**");

    RiskPaths riskPaths;
    String readme;
    String migration;

    @BeforeEach
    void setUp() throws Exception {
        RoutingProperties d = RoutingTableTest.defaults(RoutingTableTest.defaultRules());
        RoutingProperties props = new RoutingProperties(d.tierOrder(), d.tiers(), d.rules(),
                new Risk("large", Effort.HIGH, List.of("**/db/migration/**", "infra/**")), d.escalation(), d.smallModel());
        riskPaths = new RiskPaths(new RoutingTable(props), id -> AI.equals(id) ? AI_PATHS : List.of());
        git("init", "-q", "-b", "main");
        git("config", "user.email", "test@example.com");
        git("config", "user.name", "test");
        readme = commit("README.md", "hello\n");
        migration = commit("src/main/resources/db/migration/V1__x.sql", "select 1;\n");
    }

    @Test
    void aDiffIntoARiskPathTouchesIt() {
        assertThat(riskPaths.touches(null, repo, readme, migration)).isTrue();
    }

    @Test
    void aDiffOutsideTheRiskPathsDoesNot() throws Exception {
        String later = commit("README.md", "hello again\n");
        assertThat(riskPaths.touches(null, repo, migration, later)).isFalse();
    }

    @Test
    void aFileMovedOutOfARiskPathTouchesIt() throws Exception {
        git("mv", "src/main/resources/db/migration/V1__x.sql", "notes.sql");
        git("commit", "-q", "-m", "move it");
        String moved = git("rev-parse", "HEAD").strip();
        assertThat(riskPaths.touches(null, repo, migration, moved)).isTrue();
    }

    @Test
    void aNonAsciiNameInARiskPathTouchesIt() throws Exception {
        // git quotes such a name ("infra/\303\251.tf") unless told not to; a top-level glob then misses it.
        String later = commit("infra/é.tf", "x = 1\n");
        assertThat(riskPaths.touches(null, repo, migration, later)).isTrue();
    }

    @Test
    void aRiskyCommitTheBaseGainedAfterTheForkDoesNotCount() throws Exception {
        // A branch forks at the migration commit and changes only the readme; then the base gains a
        // migration of its own. The branch's own change is what counts, not how far the base moved.
        git("checkout", "-q", "-b", "feature");
        String branchHead = commit("README.md", "feature\n");
        git("checkout", "-q", "main");
        String baseHead = commit("src/main/resources/db/migration/V3__later.sql", "select 3;\n");
        assertThat(riskPaths.touches(null, repo, baseHead, branchHead)).isFalse();
    }

    @Test
    void aDiffThatCannotBeReadCountsAsRisky() {
        assertThat(riskPaths.touches(null, repo, readme, "0123456789abcdef0123456789abcdef01234567")).isTrue();
        assertThat(riskPaths.touches(null, repo, "", migration)).isTrue();
        assertThat(riskPaths.touches(null, repo.resolve("missing"), readme, migration)).isTrue();
    }

    @Test
    void projectPathsAdd() throws Exception {
        String later = commit("orange/src/main/java/com/ai/orange/harness/X.java", "class X {}\n");
        assertThat(riskPaths.touches(AI, repo, migration, later)).as("with orange-ai's list").isTrue();
        assertThat(riskPaths.touches(null, repo, migration, later)).as("a task of no project").isFalse();
        assertThat(riskPaths.touches(java.util.UUID.randomUUID(), repo, migration, later)).as("another project")
                .isFalse();
        assertThat(riskPaths.anyRisky(AI, List.of("orange/src/main/java/com/ai/orange/mcp/Y.java"))).isTrue();
        assertThat(riskPaths.anyRisky(AI, List.of("orange/src/main/java/com/ai/orange/task/Y.java"))).isFalse();
    }

    @Test
    void anEntryThatIsNoGlobMakesEveryPathRisky() throws Exception {
        RoutingProperties d = RoutingTableTest.defaults(RoutingTableTest.defaultRules());
        RiskPaths broken = new RiskPaths(new RoutingTable(new RoutingProperties(d.tierOrder(), d.tiers(), d.rules(),
                new Risk("large", Effort.HIGH, List.of()), d.escalation(), d.smallModel())), id -> List.of("src/{a"));
        assertThat(broken.anyRisky(AI, List.of("README.md"))).isTrue();
    }

    private String commit(String path, String content) throws Exception {
        Path file = repo.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        git("add", path);
        git("commit", "-q", "-m", "change " + path);
        return git("rev-parse", "HEAD").strip();
    }

    private String git(String... args) {
        return Git.run(repo, Git.QUICK, args);
    }
}
