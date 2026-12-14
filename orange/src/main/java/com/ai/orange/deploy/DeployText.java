package com.ai.orange.deploy;

import java.util.List;
import java.util.Set;

/**
 * The words of a {@code deploy_approval} item (R7 spec §5.2): the heads, the commits' subjects, the migrations
 * and guard files by name, and why it asks. Pure. What came from the repo (paths, subjects) is shown one per
 * line, with characters that would not show as themselves replaced.
 */
public final class DeployText {

    /** The most files of one kind, and commits, an item names. */
    static final int MAX_LINES = 30;
    private static final int MAX_LINE = 200;
    /** The most lines of a failed command's output an item shows. */
    static final int MAX_OUTPUT_LINES = 40;

    private DeployText() {}

    /** What the item says about a deploy. */
    public record Facts(String project, String branch, String head, String from, Set<String> reasons,
                        List<String> migrations, List<String> guards, List<String> commits) {}

    public static String title(Facts f) {
        return "Deploy " + visible(f.project()) + " at " + shortSha(f.head()) + "? " + why(f.reasons().iterator().next());
    }

    public static String body(Facts f) {
        StringBuilder s = new StringBuilder();
        s.append("orange would replace itself with ").append(visible(f.project())).append("'s ").append(visible(f.branch()))
                .append(" at ").append(shortSha(f.head())).append(".\n");
        s.append("Deployed now: ").append(f.from() == null ? "unknown" : shortSha(f.from())).append(".\n");
        s.append("\nIt asks because:");
        for (String r : f.reasons()) s.append("\n- ").append(why(r)).append(" (").append(r).append(")");
        list(s, "Migrations", f.migrations());
        list(s, "Guard files", f.guards());
        list(s, f.from() == null ? "Latest commits" : "Commits", f.commits());
        s.append("\n\nAnswer approve to deploy it, drop to leave it, or a note to drop it with that note.");
        return s.toString();
    }

    /**
     * The words of a {@code deploy_needs_laptop} item (R7 spec D5): the jar of {@code head} deploys here, but the
     * files named go live only through {@code deploy/deploy.sh} from the laptop.
     */
    public static String laptopTitle(String project, String head) {
        return "Run deploy/deploy.sh for " + visible(project) + " at " + shortSha(head);
    }

    public static String laptopBody(String project, String head, List<String> files) {
        StringBuilder s = new StringBuilder();
        s.append(visible(project)).append(" at ").append(shortSha(head))
                .append(" changes files orange does not deploy itself. Its jar deploys here as usual, but these go ")
                .append("live only when you run deploy/deploy.sh from the laptop:");
        list(s, "Files", files);
        return s.toString();
    }

    /** The title of a {@code deploy_failed} item of a deploy whose evidence failed (R7 spec §5.1). */
    public static String evidenceFailedTitle(String project, String head) {
        return "Deploy of " + visible(project) + " at " + shortSha(head) + " stopped: its evidence failed";
    }

    /**
     * The body of that item: why it stopped, and for a command that failed the command, its exit and the end of its
     * output, each line as shown ({@link #visible}), at most {@value #MAX_OUTPUT_LINES} lines of output.
     *
     * @param why      orange's own words on what happened
     * @param command  the command that failed; null when none ran (no commands, a run that failed)
     * @param exitCode its exit code; null when it had none
     * @param output   the end of its output; null when none
     */
    public static String evidenceFailedBody(String project, String head, String why, String command, Integer exitCode,
                                            String output) {
        StringBuilder s = new StringBuilder();
        s.append(visible(project)).append(" at ").append(shortSha(head))
                .append(" does not deploy: a head deploys only with passing evidence on that exact commit, and ")
                .append(visible(why)).append('.');
        if (command != null) {
            s.append("\n\nFailing command: ").append(visible(command));
            if (exitCode != null) s.append(" (exit ").append(exitCode).append(')');
        }
        output(s, output);
        s.append("\n\nNothing was deployed. The next head of the branch is a new deploy.");
        return s.toString();
    }

    /** The title of a deploy's {@code deploy_failed} item when its build failed. */
    public static String buildFailedTitle(String project, String head) {
        return "Deploy of " + visible(project) + " at " + shortSha(head) + " stopped: its build failed";
    }

    /**
     * The body of that item: why the build failed and the end of its output, each line as shown ({@link #visible}),
     * at most {@value #MAX_OUTPUT_LINES} lines of output.
     *
     * @param why    orange's own words on what happened
     * @param output the end of the build's output; null when none
     */
    public static String buildFailedBody(String project, String head, String why, String output) {
        StringBuilder s = new StringBuilder();
        s.append(visible(project)).append(" at ").append(shortSha(head))
                .append(" does not deploy: orange could not build its jar, and ").append(visible(why)).append('.');
        output(s, output);
        s.append("\n\nNothing was deployed. The next head of the branch is a new deploy.");
        return s.toString();
    }

    private static void output(StringBuilder s, String output) {
        if (output == null || output.isBlank()) return;
        List<String> lines = output.strip().lines().toList();
        s.append("\n\nEnd of its output:");
        if (lines.size() > MAX_OUTPUT_LINES) s.append("\n…");
        lines.stream().skip(Math.max(0, lines.size() - MAX_OUTPUT_LINES))
                .forEach(l -> s.append("\n    ").append(visible(l)));
    }

    /** One line for the user on why a deploy asks. */
    static String why(String reason) {
        return switch (reason) {
            case "unknown_base" -> "the deployed head is not in the mirror, so the change cannot be read";
            case "migration" -> "it changes the database (a migration)";
            case "guard" -> "it touches guard paths";
            case "ask" -> "self-deploy is ask: every deploy waits for you";
            default -> reason;
        };
    }

    private static void list(StringBuilder s, String heading, List<String> lines) {
        if (lines.isEmpty()) return;
        s.append("\n\n").append(heading).append(':');
        lines.stream().limit(MAX_LINES).forEach(l -> s.append("\n- ").append(visible(l)));
        if (lines.size() > MAX_LINES) s.append("\n- … and ").append(lines.size() - MAX_LINES).append(" more");
    }

    static String shortSha(String sha) {
        return sha == null ? "?" : sha.substring(0, Math.min(12, sha.length()));
    }

    /** A line from the repo as shown: control and format characters as {@code ?}, at most {@value #MAX_LINE} characters. */
    static String visible(String line) {
        StringBuilder out = new StringBuilder();
        line.codePoints().forEach(cp -> {
            int type = Character.getType(cp);
            boolean hidden = type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR
                    || type == Character.UNASSIGNED || type == Character.PRIVATE_USE;
            out.appendCodePoint(hidden ? '?' : cp);
        });
        return out.length() > MAX_LINE ? out.substring(0, MAX_LINE) + "…" : out.toString();
    }
}
