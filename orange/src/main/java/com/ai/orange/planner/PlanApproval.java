package com.ai.orange.planner;

import java.util.Locale;

/**
 * Whether a plan dispatches at once or asks the user first (remote-first spec §7.2). The planner
 * gives its judgement ({@code ask_first}, risky tasks); the {@code plan-approval} convention
 * overrides it either way, and orange's own rules come first: without evidence in force nothing
 * could be integrated, and approving the plan is how the user puts its proposed commands in force.
 * Pure, so the rule table is tested on its own.
 */
public final class PlanApproval {

    public static final String AUTO = "auto";
    public static final String ALWAYS = "always";
    public static final String NEVER = "never";

    private PlanApproval() {
    }

    /** What orange does with a plan; {@code DECIDE} and {@code WAIT_TRIAL} are not the user's to answer. */
    public enum Outcome { DISPATCH, ASK, DECIDE, WAIT_TRIAL }

    /** Whether the project's tests are in force, being tried, or missing. */
    public enum Evidence { IN_FORCE, TRIAL_PENDING, NONE }

    /**
     * @param outcome what to do with the plan
     * @param reason  one line; never null for {@code ASK} and {@code DECIDE}
     */
    public record Decision(Outcome outcome, String reason) {

        static final Decision DISPATCH = new Decision(Outcome.DISPATCH, null);

        static Decision ask(String reason) {
            return new Decision(Outcome.ASK, reason);
        }

        public boolean ask() {
            return outcome == Outcome.ASK;
        }
    }

    /**
     * The first rule that matches wins: no evidence in force asks (approving puts the planner's proposed
     * commands in force); a trial of proposed commands still running waits; {@code always} asks;
     * {@code never} dispatches; otherwise (auto, blank or unknown) the planner's {@code ask_first} goes to a
     * decision run and anything else dispatches. Size and risk no longer hold a plan back.
     */
    public static Decision decide(String convention, Evidence evidence, PlanJson plan) {
        if (evidence == Evidence.NONE) {
            boolean proposed = plan.evidence() != null && !plan.evidence().isEmpty();
            return Decision.ask(proposed ? "approving puts its proposed tests in force" : "no tests in force yet");
        }
        if (evidence == Evidence.TRIAL_PENDING) return new Decision(Outcome.WAIT_TRIAL, null);
        String c = convention == null ? AUTO : convention.strip().toLowerCase(Locale.ROOT);
        if (ALWAYS.equals(c)) return Decision.ask("plan-approval is always");
        if (NEVER.equals(c)) return Decision.DISPATCH;
        if (plan.askFirst()) {
            return new Decision(Outcome.DECIDE, blank(plan.reason()) ? "the planner asks first" : line(plan.reason()));
        }
        return Decision.DISPATCH;
    }

    /** The planner's text as one line: the reason is shown to the user in a title. */
    private static String line(String s) {
        return s == null ? "" : s.strip().replaceAll("\\s+", " ");
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
