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

    // ── orange_track (the user's decision of 2026-12-13) ──

    static boolean trackTyped(String repoArg, String... messages) {
        // No known repos and a chat of another project: a track names its repo, never a project.
        return TypedCommands.typed("orange_track", json("{\"repo\":\"" + repoArg + "\"}"),
                new TypedCommands.Turn(List.of(messages), UUID.randomUUID(), "other"), Set.of());
    }

    @Test
    void trackTyped() {
        assertThat(trackTyped("me/site", "track me/site")).isTrue();
        assertThat(trackTyped("me/site", "Track the repo `me/site`.")).isTrue();
        assertThat(trackTyped("me/site", "please track Me/Site")).as("owner/name ignores case").isTrue();
        assertThat(trackTyped("me/site", "track https://github.com/me/site.git")).as("a URL is its owner/name").isTrue();
        assertThat(trackTyped("https://github.com/me/site", "track me/site")).as("and the other way").isTrue();
        assertThat(trackTyped("/src/site", "track /src/site")).as("a checkout's path").isTrue();
    }

    @Test
    void trackNotTyped() {
        assertThat(trackTyped("me/site")).as("no message").isFalse();
        assertThat(trackTyped("me/site", "track me/other")).as("another repo").isFalse();
        assertThat(trackTyped("me/site", "should we track me/site?")).as("a question").isFalse();
        assertThat(trackTyped("me/site", "don't track me/site")).as("a negation").isFalse();
        assertThat(trackTyped("me/site", "track this repo")).as("no repo named").isFalse();
        assertThat(trackTyped("me/site", "track everything")).isFalse();
        assertThat(trackTyped("/src/site", "track /src/Site")).as("paths are exact").isFalse();
        assertThat(trackTyped("https://github.com/me/site/tree/main", "track https://github.com/me/site/tree/main"))
                .as("a page of the repo is not the repo").isFalse();
        assertThat(TypedCommands.typed("orange_track", json("{\"repo\":\"me/site\",\"name\":\"x\"}"),
                new TypedCommands.Turn(List.of("track me/site"), PROJECT, "web"), Set.of()))
                .as("an argument the command does not say").isFalse();
        assertThat(TypedCommands.typed("orange_project_update", json("{\"project\":\"web\",\"add_repo\":\"me/site\"}"),
                new TypedCommands.Turn(List.of("track me/site"), PROJECT, "web"), Set.of()))
                .as("a track is not an attach").isFalse();
    }

    static final String DOCKER = "{\"project\":\"web\",\"key\":\"evidence-docker\",\"value\":true}";

    @Test
    void setEvidenceDockerIsTyped() {
        assertThat(typed("orange_set", DOCKER, "set evidence-docker to true")).isTrue();
        assertThat(typed("orange_set", DOCKER, "Set evidence-docker of web to true.")).isTrue();
        assertThat(typed("orange_set", DOCKER, "please set evidence-docker for project web to `true`")).isTrue();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"evidence-docker\",\"value\":\"true\"}",
                "set evidence-docker in web to true")).isTrue();
        assertThat(typed("orange_set", DOCKER, "set evidence-docker to false")).as("another value").isFalse();
        assertThat(typed("orange_set", DOCKER, "should I set evidence-docker to true?")).as("a question").isFalse();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"evidence-docker\",\"value\":true,"
                + "\"session\":\"s1\"}", "set evidence-docker to true")).as("a session override").isFalse();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"evidence-docker\",\"value\":false}",
                "set evidence-docker to true")).as("the call sets false").isFalse();
    }

    @Test
    void setEvidenceDockerOfAnotherProjectIsNot() {
        assertThat(typed("orange_set", DOCKER, "set evidence-docker of api to true")).isFalse();
        assertThat(typed("orange_set", "{\"project\":\"api\",\"key\":\"evidence-docker\",\"value\":true}",
                "set evidence-docker to true")).as("the chat's project is web").isFalse();
        assertThat(typed("orange_set", "{\"project\":\"api\",\"key\":\"evidence-docker\",\"value\":true}",
                "set evidence-docker of api to true")).as("named").isTrue();
    }

    static final String IMAGE = "{\"project\":\"web\",\"key\":\"worker-image\",\"value\":\"node:22\"}";

    @Test
    void setWorkerImageIsTyped() {
        assertThat(typed("orange_set", IMAGE, "set the worker image to node:22")).isTrue();
        assertThat(typed("orange_set", IMAGE, "Set worker-image of web to `node:22`.")).isTrue();
        assertThat(typed("orange_set", IMAGE, "change the worker_image for project web to node:22")).isTrue();
        assertThat(typed("orange_set", IMAGE, "set the worker image to node:20")).as("another value").isFalse();
        assertThat(typed("orange_set", IMAGE, "set the worker image of api to node:22")).as("another project")
                .isFalse();
        assertThat(typed("orange_set", IMAGE, "should I set the worker image to node:22?")).as("a question")
                .isFalse();
        assertThat(typed("orange_set", "{\"project\":\"web\",\"key\":\"worker-image\",\"value\":\"node:22\","
                + "\"session\":\"s1\"}", "set the worker image to node:22")).as("a session override").isFalse();
    }
}
