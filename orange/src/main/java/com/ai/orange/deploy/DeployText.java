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
        for (String r : f.reasons()) s.append("\n- ").append(why(r)).append(" (").append(code(r)).append(")");
        list(s, "Migrations", f.migrations());
        list(s, "Guard files", f.guards());
        list(s, f.from() == null ? "Latest commits" : "Commits", f.commits());
        s.append("\n\nAnswer approve in the orange web app to deploy it (it asks you to confirm), drop to leave it,"
                + " or a note to drop it with that note.");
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

    /** The most characters of a deploy's note a status or a brief line shows. */
    static final int MAX_NOTE = 160;

    /**
     * orange's deploys in lines (R7 spec §5.7), the same for the status and the brief, every age counted to
     * {@code now}: {@code deployed 0123abcd 3 h ago}, then each deploy under way ({@code deploy 89abcdef: building
     * 4 min ago}), then {@code last failed deploy: 4567cdef rolled back 1 d ago: <note>}. Empty for null facts.
     */
    public static List<String> lines(DeployFacts f, java.time.OffsetDateTime now) {
        if (f == null) return List.of();
        List<String> out = new java.util.ArrayList<>();
        DeployFacts.Line d = f.deployed();
        if (d != null) {
            out.add("deployed " + head8(d.head()) + age(d.at(), now) + (Deploy.LAPTOP.equals(d.status())
                    ? " from the laptop" : ""));
        } else if (!f.open().isEmpty() || f.failed() != null) {
            out.add("deployed head unknown");
        }
        for (DeployFacts.Line o : f.open()) {
            StringBuilder l = new StringBuilder("deploy ").append(head8(o.head())).append(": ").append(words(o.status()));
            boolean asking = Deploy.ASKING.equals(o.status());
            if (asking && o.reason() != null) l.append(" (").append(visible(o.reason())).append(')');
            l.append(age(o.at(), now)).append(note(o.note()));
            if (asking) l.append("; approve it in the orange web app, or drop it");
            out.add(l.toString());
        }
        DeployFacts.Line x = f.failed();
        if (x != null) {
            out.add("last failed deploy: " + head8(x.head()) + " " + words(x.status()) + age(x.at(), now) + note(x.note()));
        }
        return out;
    }

    /** A status in words: {@code build_failed} is {@code build failed}. */
    private static String words(String status) {
        return status == null ? "?" : visible(status.replace('_', ' '));
    }

    /** {@code  3 h ago}, with its leading space; empty when the time is unknown or cannot be read. */
    private static String age(String at, java.time.OffsetDateTime now) {
        if (at == null || now == null) return "";
        try {
            return " " + com.ai.orange.text.Ages.of(java.time.OffsetDateTime.parse(at), now);
        } catch (java.time.format.DateTimeParseException e) {
            return "";
        }
    }

    /** {@code : <note>} on one line, at most {@value #MAX_NOTE} characters; empty for none. */
    private static String note(String note) {
        if (note == null || note.isBlank()) return "";
        String flat = visible(note.replaceAll("\\s+", " ").strip());
        return ": " + (flat.length() > MAX_NOTE ? flat.substring(0, MAX_NOTE - 1) + "…" : flat);
    }

    /** The first 8 characters of a commit, as the status and the brief show it. */
    static String head8(String sha) {
        return sha == null ? "?" : visible(sha.substring(0, Math.min(8, sha.length())));
    }

    private static void output(StringBuilder s, String output) {
        if (output == null || output.isBlank()) return;
        List<String> lines = output.strip().lines().toList();
        s.append("\n\nEnd of its output:");
        if (lines.size() > MAX_OUTPUT_LINES) s.append("\n…");
        lines.stream().skip(Math.max(0, lines.size() - MAX_OUTPUT_LINES))
                .forEach(l -> s.append("\n    ").append(visible(l)));
    }

    /** The title of a {@code deploy_stuck} item: a deploy the supervisor has not moved on. */
    public static String stuckTitle(String project, String head, String status, java.time.Duration waited) {
        return "Deploy of " + visible(project) + " at " + shortSha(head) + " stuck " + status + " for "
                + minutes(waited);
    }

    /** What to check, and how out: {@code orange_resume} ends a {@code ready} deploy, never a deploying one. */
    public static String stuckBody(String project, String head, String status, java.time.Duration waited) {
        StringBuilder s = new StringBuilder();
        s.append("The deploy of ").append(visible(project)).append(" at ").append(shortSha(head)).append(" has been ")
                .append(status).append(" for ").append(minutes(waited))
                .append(". It holds orange: nothing new starts until the supervisor moves it on.\n\n");
        if ("ready".equals(status)) {
            s.append("The supervisor has not taken it. Check on the VPS that its timer runs (systemctl status "
                    + "orange-deployer.timer) and its log (/var/log/orange/deploys.log, journalctl -u "
                    + "orange-deployer).\n\nTo go on without it: orange_resume drops this deploy and lifts its "
                    + "hold. Its head can be asked for again later with orange_deploy_now.");
        } else {
            s.append("The supervisor took it and has not marked it healthy or rolled back. Check its log "
                    + "(/var/log/orange/deploys.log, journalctl -u orange-deployer) and whether a tick still runs "
                    + "(systemctl status orange-deployer.service); deploy/README.md has the runbook.\n\n"
                    + "orange_resume does not touch a deploying deploy: root owns it, and the next tick of the "
                    + "supervisor finishes it.");
        }
        return s.toString();
    }

    private static String minutes(java.time.Duration d) {
        long m = d.toMinutes();
        return m >= 1 ? m + " min" : d.toSeconds() + " s";
    }

    /** Why an {@code auto} deploy asks when the project has no {@code risk-paths}: its reason is {@code guard}. */
    static final String NO_RISK_PATHS = "no_risk_paths";

    /** The reason a deploy row records for one of {@link #why}'s. */
    static String code(String reason) {
        return NO_RISK_PATHS.equals(reason) ? "guard" : reason;
    }

    /** One line for the user on why a deploy asks. */
    static String why(String reason) {
        return switch (reason) {
            case "unknown_base" -> "the deployed head is not in the mirror, so the change cannot be read";
            case "migration" -> "it changes the database (a migration)";
            case "guard" -> "it touches guard paths";
            case NO_RISK_PATHS -> "no risk-paths set: every deploy asks until they are";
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
