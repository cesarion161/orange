package com.ai.orange.images;

import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Whether a failed build is worth another try (spec §6.4). Pure.
 *
 * <p>Registry 429 and 5xx, TLS and connect timeouts, a reset connection, a name that did not resolve and
 * apt's "Temporary failure resolving" or 503 are the network's: <b>transient</b>. A parse error, a
 * {@code RUN} that exits non-zero without one of those, a context orange cannot resolve and a failed smoke
 * check are the inputs': <b>deterministic</b>. Anything else is <b>unknown</b>: transient once, then
 * deterministic.
 */
public final class BuildFailures {

    public enum Kind { TRANSIENT, DETERMINISTIC, UNKNOWN }

    /**
     * What becomes of the image after a failed attempt.
     *
     * @param status     {@link WorkerImage#RETRYING} or {@link WorkerImage#FAILED}
     * @param retryAfter when to try again; null when it failed for good
     */
    public record Next(String status, Duration retryAfter) {}

    /** The waits before the second, third and fourth attempt; the fourth failure is final. */
    static final List<Duration> RETRIES = List.of(Duration.ofMinutes(2), Duration.ofMinutes(10), Duration.ofMinutes(30));

    private static final List<Pattern> TRANSIENT = List.of(
            Pattern.compile("Too Many Requests|toomanyrequests", Pattern.CASE_INSENSITIVE),
            // A server's answer: a 5xx with its reason phrase, or a status a registry client reports.
            Pattern.compile("\\b5\\d\\d\\s+(Internal Server Error|Not Implemented|Bad Gateway|Service Unavailable"
                    + "|Gateway Time-?out)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("unexpected status[^\\n]*\\b5\\d\\d\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("TLS handshake timeout|i/o timeout|connection timed out|dial tcp[^\\n]*timeout"
                    + "|Client\\.Timeout exceeded|context deadline exceeded", Pattern.CASE_INSENSITIVE),
            Pattern.compile("connection reset|Connection refused|unexpected EOF|broken pipe", Pattern.CASE_INSENSITIVE),
            Pattern.compile("Temporary failure resolving|Temporary failure in name resolution|no such host"
                    + "|Could not resolve", Pattern.CASE_INSENSITIVE));

    private static final List<Pattern> DETERMINISTIC = List.of(
            Pattern.compile("dockerfile parse error|unknown instruction|failed to parse", Pattern.CASE_INSENSITIVE),
            Pattern.compile("did not complete successfully: exit code: \\d+"),
            Pattern.compile("(?m)^smoke: "),
            Pattern.compile("(?m)^inputs: "));

    /** A BuildKit step header ({@code #5 [2/6] RUN …}): it quotes the Dockerfile, it says nothing of how it went. */
    private static final Pattern STEP_HEADER = Pattern.compile("^#\\d+ \\[[^\\]]*\\] ");

    private BuildFailures() {}

    /**
     * @param log               the build's log, or the smoke check's or orange's own reason
     * @param unknownSeenBefore whether the previous attempt of the same inputs failed in an unknown way
     */
    public static Kind classify(String log, boolean unknownSeenBefore) {
        String text = withoutStepHeaders(log == null ? "" : log);
        for (Pattern p : TRANSIENT) if (p.matcher(text).find()) return Kind.TRANSIENT;
        for (Pattern p : DETERMINISTIC) if (p.matcher(text).find()) return Kind.DETERMINISTIC;
        return unknownSeenBefore ? Kind.DETERMINISTIC : Kind.UNKNOWN;
    }

    /**
     * @param attempts          the attempts made so far, this one included
     * @param unknownSeenBefore whether the previous attempt failed in an unknown way
     */
    public static Next next(int attempts, Kind kind, boolean unknownSeenBefore) {
        if (kind == Kind.DETERMINISTIC || (kind == Kind.UNKNOWN && unknownSeenBefore)) {
            return new Next(WorkerImage.FAILED, null);
        }
        if (attempts < 1 || attempts > RETRIES.size()) {
            return attempts < 1 ? new Next(WorkerImage.RETRYING, RETRIES.getFirst()) : new Next(WorkerImage.FAILED, null);
        }
        return new Next(WorkerImage.RETRYING, RETRIES.get(attempts - 1));
    }

    private static String withoutStepHeaders(String log) {
        StringBuilder sb = new StringBuilder(log.length());
        for (String line : log.split("\n", -1)) {
            if (!STEP_HEADER.matcher(line).find()) sb.append(line).append('\n');
        }
        return sb.toString();
    }
}
