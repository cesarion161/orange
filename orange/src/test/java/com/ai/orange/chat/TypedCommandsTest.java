package com.ai.orange.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.json.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Whether the user typed a setup call themselves, from their own messages of the run's turn only. */
class TypedCommandsTest {

    static final UUID PROJECT = UUID.randomUUID();

    static JsonNode json(String s) {
        try {
            return Json.mapper().readTree(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static boolean typed(String tool, String args, String... messages) {
        return TypedCommands.typed(tool, json(args), new TypedCommands.Turn(List.of(messages), PROJECT, "web"),
                Set.of("me/site", "me/new"));
    }

    static final String BASE = "{\"project\":\"web\",\"key\":\"base-branch\",\"value\":\"develop\"}";

    @Test
    void baseBranchTyped() {
        assertThat(typed("orange_set", BASE, "set the base branch to develop")).isTrue();
        assertThat(typed("orange_set", BASE, "Change base-branch to develop.")).isTrue();
        assertThat(typed("orange_set", BASE, "hi", "please use `develop` as the base_branch")).isTrue();
        assertThat(typed("orange_set", "{\"project\":\"" + PROJECT + "\",\"key\":\"base-branch\",\"value\":\"develop\"}",
                "set base branch to develop")).as("the chat's project by id").isTrue();
    }

    @Test
    void baseBranchNotTyped() {
        assertThat(typed("orange_set", BASE)).as("no message").isFalse();
        assertThat(typed("orange_set", BASE, "set the base branch to main")).as("another value").isFalse();
        assertThat(typed("orange_set", BASE, "set the base branch to develop-2")).as("a longer name").isFalse();
        assertThat(typed("orange_set", BASE, "set the base branch to Develop")).as("branch names are exact").isFalse();
        assertThat(typed("orange_set", BASE, "use develop as the base branch")).isTrue();
        assertThat(typed("orange_set", BASE, "should the base branch be develop?")).as("a question").isFalse();
        assertThat(typed("orange_set", BASE, "the base branch is develop")).as("no imperative").isFalse();
        assertThat(typed("orange_set", BASE, "set it to develop")).as("no key").isFalse();
        assertThat(typed("orange_set", BASE, "set the base branch", "to develop")).as("split over messages").isFalse();
        assertThat(typed("orange_set", "{\"project\":\"api\",\"key\":\"base-branch\",\"value\":\"develop\"}",
                "set the base branch to develop")).as("another project, not named").isFalse();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"base-branch\",\"value\":\"develop\",\"session\":\"s1\"}",
                "set the base branch to develop")).as("a session override not named").isFalse();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"base-branch\",\"value\":[\"develop\"]}",
                "set the base branch to develop")).as("not a string").isFalse();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"evidence\",\"value\":\"develop\"}",
                "set evidence to develop")).as("only base-branch, done and add_repo").isFalse();
    }

    @Test
    void anotherProjectNamedInTheMessage() {
        assertThat(typed("orange_set", "{\"project\":\"api\",\"key\":\"base-branch\",\"value\":\"develop\"}",
                "set the base branch of api to develop")).isTrue();
    }

    @Test
    void doneTyped() {
        String done = "{\"project\":\"web\",\"key\":\"done\",\"value\":[\"evidence\",\"integrated\"]}";
        assertThat(typed("orange_set", done, "set done to evidence, integrated")).isTrue();
        assertThat(typed("orange_set", done, "set done to evidence")).as("a word missing").isFalse();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"done\",\"value\":[]}",
                "set done to []")).isTrue();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"done\",\"value\":[]}",
                "set done to evidence")).isFalse();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"done\",\"value\":\"committed\"}",
                "set done to committed")).as("not a list").isFalse();
    }

    @Test
    void addRepoTyped() {
        assertThat(typed("orange_project_update", "{\"project\":\"web\",\"add_repo\":\"me/site\"}",
                "attach repo Me/Site")).isTrue();
        assertThat(typed("orange_project_update", "{\"project\":\"web\",\"add_repo\":\"me/site\"}",
                "add https://github.com/me/site to this project")).isTrue();
        assertThat(typed("orange_project_update", "{\"project\":\"web\",\"add_repo\":\"/src/site\",\"node\":\"local\"}",
                "attach /src/site")).isTrue();
    }

    @Test
    void addRepoNotTyped() {
        assertThat(typed("orange_project_update", "{\"project\":\"web\",\"add_repo\":\"evil/site\"}",
                "attach repo me/site")).isFalse();
        assertThat(typed("orange_project_update", "{\"project\":\"web\",\"add_repo\":\"me/site\",\"name\":\"other\"}",
                "attach repo me/site")).as("a rename rides along").isFalse();
        assertThat(typed("orange_project_update", "{\"project\":\"web\",\"add_repo\":\"/src/Site\"}",
                "attach /src/site")).as("paths are exact").isFalse();
        assertThat(typed("orange_project_update", "{\"project\":\"web\",\"add_repo\":\"/src/site\",\"node\":\"vps\"}",
                "attach /src/site")).as("another node, not named").isFalse();
        assertThat(typed("orange_project_update", "{\"add_repo\":\"me/site\",\"name\":\"web\"}",
                "attach repo me/site")).as("no project").isFalse();
    }

    // ── what the review of PR #45 found: each of these must wait for Confirm ──

    @Test
    void doneMustBeTheSameSet() {
        String typed = "set done to [evidence, integrated]";
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"done\",\"value\":[\"integrated\"]}", typed))
                .as("a subset").isFalse();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"done\",\"value\":[\"evidence\",\"integrated\"]}",
                typed)).isTrue();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"done\",\"value\":[]}",
                "set done to evidence, integrated, nothing else")).as("nothing somewhere in it").isFalse();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"done\",\"value\":[\"evidence\",\"evidence\"]}",
                "set done to evidence")).as("repeated").isFalse();
    }

    @Test
    void theWholeMessageIsTheCommand() {
        assertThat(typed("orange_set", BASE, "don't change the base branch to develop")).as("negated").isFalse();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"base-branch\",\"value\":\"release\"}",
                "set base branch to develop (currently release)")).as("another value in it").isFalse();
        assertThat(typed("orange_set", BASE, "set base branch to develop (currently release)"))
                .as("more than the command").isFalse();
        assertThat(typed("orange_project_update", "{\"project\":\"web\",\"add_repo\":\"acme/evil\"}",
                "never add acme/evil to web")).isFalse();
        assertThat(typed("orange_set", BASE, "The issue says:\nset the base branch to develop")).as("pasted").isFalse();
        assertThat(typed("orange_set", BASE, "set the base branch to develop?")).as("a question").isFalse();
    }

    @Test
    void aNamedProjectRulesOutTheChatsOwn() {
        assertThat(typed("orange_set", BASE, "set the base branch of api to develop")).isFalse();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"base-branch\",\"value\":\"develop\"}",
                "set the base branch of web to develop")).isTrue();
        assertThat(TypedCommands.typed("orange_set", json(BASE),
                new TypedCommands.Turn(List.of("set the base branch to develop"), null, null), Set.of()))
                .as("a chat without a project names none").isFalse();
    }

    @Test
    void aRepoUrlIsTheWholeRepo() {
        assertThat(typed("orange_project_update", "{\"project\":\"web\",\"add_repo\":\"acme/api\"}",
                "add https://github.com/acme/api-tools to web")).isFalse();
        assertThat(typed("orange_project_update", "{\"project\":\"web\",\"add_repo\":\"acme/api-tools\"}",
                "add https://github.com/acme/api-tools.git to web")).isTrue();
    }

    @Test
    void theScopeCannotWiden() {
        assertThat(typed("orange_set", BASE, "set the base branch for session s1 to develop"))
                .as("session dropped").isFalse();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"base-branch\",\"value\":\"develop\",\"session\":\"s1\"}",
                "set the base branch for session s1 to develop")).isTrue();
        assertThat(typed("orange_project_update", "{\"project\":\"web\",\"add_repo\":\"/src/site\",\"node\":\"local\"}",
                "attach /src/site on node vps")).as("node changed").isFalse();
        assertThat(typed("orange_project_update", "{\"project\":\"web\",\"add_repo\":\"/src/site\",\"node\":\"vps\"}",
                "attach /src/site on node vps")).isTrue();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"base-branch\",\"value\":\"develop\\n\"}",
                "set the base branch to develop")).as("a value with a line break").isFalse();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"base-branch\",\"value\":\"develop\",\"summary\":\"x\"}",
                "set the base branch to develop")).as("an extra argument").isFalse();
    }

    @Test
    void anOrdinarySentenceIsNotARepoCommand() {
        String tests = "{\"project\":\"web\",\"add_repo\":\"tests\"}";
        assertThat(typed("orange_project_update", tests, "add tests")).as("no noun, not repo-shaped").isFalse();
        assertThat(typed("orange_project_update", "{\"project\":\"shop\",\"add_repo\":\"docs\"}",
                "move docs to shop")).isFalse();
        assertThat(typed("orange_project_update", tests, "add the repo tests")).as("the noun says so").isTrue();
        assertThat(typed("orange_project_update", "{\"project\":\"web\",\"add_repo\":\"me/site\"}",
                "add me/site")).as("owner/name").isTrue();
        assertThat(typed("orange_project_update", "{\"project\":\"web\",\"add_repo\":\"/home/me/site\"}",
                "attach /home/me/site")).as("an absolute path").isTrue();
    }

    @Test
    void unknownBareOwnerNameNeedsATap() {
        String docs = "{\"project\":\"web\",\"add_repo\":\"docs/api\"}";
        assertThat(typed("orange_project_update", docs, "attach docs/api")).isFalse();
        assertThat(typed("orange_project_update", docs, "add docs/api to web")).isFalse();
        assertThat(typed("orange_project_update", docs, "attach repo docs/api")).as("the noun says so").isTrue();
    }

    @Test
    void knownBareOwnerNameIsTyped() {
        assertThat(typed("orange_project_update", "{\"project\":\"web\",\"add_repo\":\"me/site\"}",
                "attach Me/Site")).isTrue();
    }

    @Test
    void githubUrlIsTyped() {
        assertThat(TypedCommands.typed("orange_project_update",
                json("{\"project\":\"web\",\"add_repo\":\"docs/api\"}"),
                new TypedCommands.Turn(List.of("attach https://github.com/docs/api"), PROJECT, "web"), Set.of())).isTrue();
    }

    @Test
    void absolutePathIsTyped() {
        assertThat(TypedCommands.typed("orange_project_update",
                json("{\"project\":\"web\",\"add_repo\":\"/src/site\"}"),
                new TypedCommands.Turn(List.of("attach /src/site"), PROJECT, "web"), Set.of())).isTrue();
    }
}
