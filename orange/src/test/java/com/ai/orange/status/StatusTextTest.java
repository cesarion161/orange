package com.ai.orange.status;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.brief.BriefSnapshot.Milestone;
import com.ai.orange.brief.OnTrack;
import com.ai.orange.deploy.DeployFacts;
import com.ai.orange.status.StatusReport.Pause;
import com.ai.orange.status.StatusReport.PlanLine;
import com.ai.orange.status.StatusReport.ProjectStatus;
import com.ai.orange.status.StatusReport.TaskLine;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StatusTextTest {

    static ProjectStatus project(String name, int running, int openAttention, Milestone milestone) {
        Map<String, Integer> byState = new LinkedHashMap<>();
        if (running > 0) byState.put("running", running);
        List<TaskLine> tasks = new ArrayList<>();
        for (int i = 0; i < running; i++) tasks.add(new TaskLine("0000000" + i, "Task " + i, "running", null));
        return new ProjectStatus("id-" + name, name, List.of(), byState, tasks, 0,
                milestone == null ? List.of() : List.of(milestone), openAttention);
    }

    static Milestone behind(String text) {
        return new Milestone("m", text, "2026-12-01T23:59Z", 5, 50, false, 0, Map.of("merged", 1, "stuck", 1),
                OnTrack.BEHIND);
    }

    @Test
    void startContextStaysShort() {
        List<ProjectStatus> many = new ArrayList<>();
        for (int i = 0; i < 15; i++) many.add(project("project-" + i, 2, 1, behind("beta " + i)));
        StatusReport report = new StatusReport("2026-11-16T10:00Z", new Pause("user: lunch", null, "2026-11-16T09:00Z"),
                many, 15, 3, 30, List.of(new TaskLine("abcdef12", "Loose", "needs_human", null)));

        String context = StatusText.startContext(report);

        List<String> lines = context.lines().toList();
        assertThat(lines).hasSizeLessThanOrEqualTo(8);
        assertThat(lines.getFirst()).contains("paused").contains("user: lunch");
        assertThat(context).contains("project-0: 2 running, 1 needs you, milestone \"beta 0\" behind");
        assertThat(context).contains("more");
        assertThat(context).contains("15 items").contains("3 urgent");
        assertThat(lines.getLast()).isEqualTo("Ask \"what's the status\" or hand over work: \"build X in <project>\".");
    }

    @Test
    void plansOrangeDecidesShowWithTheirReason() {
        ProjectStatus one = new ProjectStatus("id", "sandbox",
                List.of(new PlanLine("p1", "deciding", "Add search", "waiting for the evidence trial", "2026-11-16T09:00Z")),
                Map.of(), List.of(), 0, List.of(), 0);
        ProjectStatus two = new ProjectStatus("id2", "web",
                List.of(new PlanLine("p2", "deciding", "A", "the planner asks first", "2026-11-16T09:00Z"),
                        new PlanLine("p3", "deciding", "B", null, "2026-11-16T09:00Z")),
                Map.of(), List.of(), 0, List.of(), 0);
        StatusReport report = new StatusReport("2026-11-16T10:00Z", null, List.of(one, two), 0, 0, 0, List.of());

        assertThat(StatusText.startContext(report))
                .contains("sandbox: 1 plan orange decides (waiting for the evidence trial)")
                .contains("web: 2 plans orange decides");
        assertThat(StatusText.text(report))
                .contains("plan p1 is being decided by orange: \"Add search\" (waiting for the evidence trial)")
                .contains("plan p3 is being decided by orange: \"B\"");
    }

    @Test
    void startContextSaysWhatOrangeDecided() {
        StatusReport report = new StatusReport("2026-11-16T10:00Z", null, List.of(project("quiet", 0, 0, null)), 0, 0, 0,
                List.of(), Map.of(), new StatusReport.Decided(3, "Sun 15 Nov 10:00"));

        String context = StatusText.startContext(report);

        assertThat(context).contains("orange decided 3 things since Sun 15 Nov 10:00; orange_attention status=resolved lists them");
        assertThat(context.lines().toList().getLast()).isEqualTo(
                "Ask \"what's the status\" or hand over work: \"build X in <project>\".");
    }

    @Test
    void theDecidedLineTakesTheHintsPlaceWhenTheLinesRunOut() {
        List<ProjectStatus> many = new ArrayList<>();
        for (int i = 0; i < 15; i++) many.add(project("project-" + i, 2, 1, behind("beta " + i)));
        StatusReport report = new StatusReport("2026-11-16T10:00Z", null, many, 15, 3, 30, List.of(), Map.of(),
                new StatusReport.Decided(1, "Sun 15 Nov 10:00"));

        List<String> lines = StatusText.startContext(report).lines().toList();

        assertThat(lines).hasSizeLessThanOrEqualTo(8);
        assertThat(lines.getLast()).startsWith("orange decided 1 thing since");
        assertThat(String.join("\n", lines)).doesNotContain("Ask \"what's the status\"");
    }

    @Test
    void noDecisionsNoLine() {
        StatusReport report = new StatusReport("2026-11-16T10:00Z", null, List.of(project("quiet", 0, 0, null)), 0, 0, 0,
                List.of());

        assertThat(StatusText.startContext(report)).doesNotContain("orange decided");
    }

    @Test
    void startContextSaysNothingWaitsWhenNothingDoes() {
        StatusReport report = new StatusReport("2026-11-16T10:00Z", null, List.of(project("quiet", 0, 0, null)), 0, 0, 0,
                List.of());

        String context = StatusText.startContext(report);

        assertThat(context).doesNotContain("paused");
        assertThat(context).contains("quiet: nothing in flight");
        assertThat(context.toLowerCase()).contains("nothing waits for you");
        assertThat(context.lines().count()).isEqualTo(3);
    }

    @Test
    void theDeployHoldShowsApartFromThePause() {
        StatusReport held = new StatusReport("2026-11-16T10:00Z", null, List.of(project("quiet", 0, 0, null)), 0, 0, 1,
                List.of(), Map.of(), null, new StatusReport.Hold("0123abcd-0000-7000-8000-00000000cafe",
                "2026-11-16T09:55Z"));

        String text = StatusText.text(held);
        assertThat(text).contains("deploy hold: 0000cafe since 2026-11-16T09:55Z").doesNotContain("paused");
        assertThat(text).as("a hold is not a pause, and the scheduler line says so").doesNotContain("Scheduler: running.");
        assertThat(StatusText.startContext(held)).contains("deploy hold: 0000cafe since 2026-11-16T09:55Z");

        StatusReport both = new StatusReport("2026-11-16T10:00Z", new Pause("user: lunch", null, "2026-11-16T09:00Z"),
                List.of(), 0, 0, 0, List.of(), Map.of(), null, held.hold());
        assertThat(StatusText.text(both)).contains("orange is paused (user: lunch)").contains("deploy hold: 0000cafe");
    }

    @Test
    void aFailedRollbacksHoldTellsTheUserToResume() {
        StatusReport held = new StatusReport("2026-11-16T10:00Z", null, List.of(), 0, 0, 0, List.of(), Map.of(), null,
                new StatusReport.Hold("0123abcd-0000-7000-8000-00000000cafe", "2026-11-16T09:55Z", true));

        assertThat(StatusText.text(held)).contains("deploy hold: 0000cafe since 2026-11-16T09:55Z: a failed rollback "
                + "holds orange until orange_resume").contains("run orange_resume").doesNotContain("deploying itself");
        assertThat(StatusText.startContext(held)).contains("a failed rollback holds orange until orange_resume");
    }

    static final String HEAD = "0123abcd" + "e".repeat(32);
    static final String NEXT = "89abcdef" + "1".repeat(32);
    static final String BROKEN = "4567cdef" + "2".repeat(32);

    static StatusReport withDeploys(DeployFacts deploys) {
        return new StatusReport("2026-11-16T10:00Z", null, List.of(project("quiet", 0, 0, null)), 0, 0, 0, List.of(),
                Map.of(), null, null, deploys);
    }

    @Test
    void theDeployedHeadAndItsAgeShow() {
        DeployFacts f = new DeployFacts(new DeployFacts.Line("d1", HEAD, "healthy", "auto", null, "2026-11-16T07:00Z"),
                List.of(), null);

        String text = StatusText.text(withDeploys(f));

        assertThat(text).contains("\ndeployed 0123abcd 3 h ago\n").doesNotContain(HEAD);
    }

    @Test
    void aLaptopDeployAndAHeadFromTheDeployedFileSaySo() {
        assertThat(StatusText.text(withDeploys(new DeployFacts(new DeployFacts.Line(null, HEAD, "laptop", null, null,
                "2026-11-16T09:48Z"), List.of(), null)))).contains("deployed 0123abcd 12 min ago from the laptop");
        assertThat(StatusText.text(withDeploys(new DeployFacts(new DeployFacts.Line(null, HEAD, DeployFacts.FILE, null,
                null, null), List.of(), null)))).contains("deployed 0123abcd\n");
    }

    @Test
    void aWaitingAndARunningDeployShowWithTheirState() {
        DeployFacts f = new DeployFacts(new DeployFacts.Line("d1", HEAD, "healthy", "auto", null, "2026-11-16T07:00Z"),
                List.of(new DeployFacts.Line("d2", NEXT, "building", "auto", null, "2026-11-16T09:56Z"),
                        new DeployFacts.Line("d3", BROKEN, "asking", "migration", null, "2026-11-16T08:00Z")),
                null);

        String text = StatusText.text(withDeploys(f));

        assertThat(text).contains("deploy 89abcdef: building 4 min ago");
        assertThat(text).contains("deploy 4567cdef: asking (migration) 2 h ago; approve it in the orange web app, or drop it");
        assertThat(text.indexOf("deploy 89abcdef")).as("running first").isLessThan(text.indexOf("deploy 4567cdef"));
    }

    @Test
    void theLastFailureShowsWithItsNoteOnOneLine() {
        DeployFacts f = new DeployFacts(new DeployFacts.Line("d1", HEAD, "healthy", "auto", null, "2026-11-14T10:00Z"),
                List.of(), new DeployFacts.Line("d4", BROKEN, "rolled_back", "auto",
                        "not healthy\nafter 180 s\u202e", "2026-11-15T10:00Z"));

        String text = StatusText.text(withDeploys(f));

        assertThat(text).contains("last failed deploy: 4567cdef rolled back 24 h ago: not healthy after 180 s?");
        assertThat(text).contains("deployed 0123abcd 2 d ago");
    }

    @Test
    void noDeployFactsNoDeployLines() {
        String text = StatusText.text(withDeploys(null));

        assertThat(text).doesNotContain("deploy");
        assertThat(withDeploys(null).toJson().has("deploys")).isTrue();
    }

    @Test
    void startContextWithoutProjectsSaysHowToStartOne() {
        String context = StatusText.startContext(new StatusReport("2026-11-16T10:00Z", null, List.of(), 0, 0, 0, List.of()));

        assertThat(context).contains("No active project");
        assertThat(context.lines().count()).isLessThanOrEqualTo(8);
    }

    @Test
    void namesWithLineBreaksStayOnOneLine() {
        StatusReport report = new StatusReport("2026-11-16T10:00Z", null,
                List.of(project("evil\nname", 1, 0, behind("two\nlines"))), 0, 0, 1, List.of());

        String context = StatusText.startContext(report);

        assertThat(context.lines().count()).isEqualTo(3);
        assertThat(context).contains("evil name: 1 running, milestone \"two lines\" behind");
    }

    @Test
    void theFullTextHasEveryProjectsPlansTasksAndMilestones() {
        ProjectStatus p = new ProjectStatus("id", "sandbox",
                List.of(new PlanLine("p1", "asking", "Rewrite storage", "it touches the migrations", "2026-11-16T09:00Z")),
                Map.of("needs_human", 1), List.of(new TaskLine("abcdef12", "Build auth", "needs_human", "Beta")), 2,
                List.of(behind("Beta")), 1);
        StatusReport report = new StatusReport("2026-11-16T10:00Z", null, List.of(p), 1, 1, 0,
                List.of(new TaskLine("12345678", "Loose", "running", null)));

        String text = StatusText.text(report);

        assertThat(text).contains("sandbox").contains("Rewrite storage").contains("it touches the migrations")
                .contains("abcdef12").contains("Build auth").contains("Beta").contains("behind")
                .contains("2 integrated today").contains("12345678").contains("No project");
    }

    @Test
    void theImageLineOfAReadyABuildingAndADefaultProject() {
        StatusReport.ImageLine ready = new StatusReport.ImageLine(StatusReport.ImageLine.READY,
                "orange-project-1234abcd:plain-0123456789abcdef", "build_files", "eclipse-temurin:27-jdk", true,
                List.of("snake (rust)"));
        assertThat(StatusText.imageLine(ready)).isEqualTo("image: orange-project-1234abcd:plain-0123456789abcdef "
                + "(build_files: eclipse-temurin:27-jdk), evidence-docker; left out: snake (rust)");
        assertThat(StatusText.imageLine(new StatusReport.ImageLine(StatusReport.ImageLine.READY, "t:1", "convention",
                "node:22", false, List.of()))).isEqualTo("image: t:1 (convention: node:22)");
        assertThat(StatusText.imageLine(new StatusReport.ImageLine(StatusReport.ImageLine.BUILDING, null, null, null,
                false, List.of()))).isEqualTo("image: building");
        assertThat(StatusText.imageLine(new StatusReport.ImageLine(StatusReport.ImageLine.FAILED, null, null, null,
                false, List.of()))).isEqualTo("image: failed (see the item)");
        assertThat(StatusText.imageLine(new StatusReport.ImageLine(StatusReport.ImageLine.DEFAULT, null, null, null,
                false, List.of()))).isEqualTo("image: default");

        ProjectStatus p = new ProjectStatus("id", "sandbox", List.of(), Map.of(), List.of(), 0, List.of(), 0, ready);
        String text = StatusText.text(new StatusReport("2026-11-16T10:00Z", null, List.of(p), 0, 0, 0, List.of()));
        assertThat(text).contains("\n  image: orange-project-1234abcd:plain-0123456789abcdef (build_files: ");
    }

    @Test
    void leftOutNotesAreWhatDetectionLeftOut() {
        assertThat(StatusService.leftOut(List.of("the evidence command enters orange/",
                "snake (rust) is left out: use .orange/worker.Dockerfile or set worker-image", "detected java in orange")))
                .containsExactly("snake (rust)");
    }
}
