package com.ai.orange.run;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Whether a head needs a diff review (remote-first spec §7.3): evidence commands are the gate, a
 * review is optional. The {@code review} convention says {@code never}, {@code risky} (the default:
 * a task that asks for one, or work that is risky) or {@code always}. A task's own flag adds a review
 * under {@code risky} but never overrides {@code never}, which is the user's word.
 *
 * <p>One exception (R5 spec §6.5, builder's call): a change to the worker image's inputs is always reviewed,
 * {@code never} included. A merged fragment shapes the sandbox of every later run of the project, and can make
 * a toolchain report success, which no check of orange's can see.
 */
public final class ReviewPolicy {

    public enum Mode {
        NEVER, RISKY, ALWAYS;

        /** {@code never}, {@code risky} or {@code always}; anything else is the default, {@code risky}. */
        public static Mode parse(JsonNode value) {
            if (value == null || !value.isTextual()) return RISKY;
            return switch (value.asText()) {
                case "never" -> NEVER;
                case "always" -> ALWAYS;
                default -> RISKY;
            };
        }
    }

    private ReviewPolicy() {}

    /** @param imageInputs the work changes the worker image's inputs */
    public static boolean required(Mode mode, boolean taskAsks, boolean risky, boolean imageInputs) {
        if (imageInputs) return true;
        return switch (mode) {
            case NEVER -> false;
            case RISKY -> taskAsks || risky;
            case ALWAYS -> true;
        };
    }
}
