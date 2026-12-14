package com.ai.orange.harness.container;

import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * The proof that a container's command was started by orange's entrypoint. The entrypoint prints
 * {@code orange-entry <nonce>} as its first act; once that line has been the first line of the
 * container's output, an exit code of 125, 126 or 127 is the command's own, not docker's.
 */
public final class Nonce {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String PREFIX = "orange-entry ";

    private Nonce() {}

    /** 16 random hex characters. */
    public static String fresh() {
        byte[] b = new byte[8];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    /** What the entrypoint prints for {@code nonce}. */
    public static String line(String nonce) {
        return PREFIX + nonce;
    }

    /** Watches the first line of an output stream for one container's nonce line. */
    public static final class Watch {
        private final String expected;
        private boolean first = true;
        private boolean seen;

        public Watch(String nonce) {
            this.expected = nonce == null ? null : line(nonce);
        }

        /**
         * Looks at a line of the output, in order. Only the first line it is given can be the nonce line.
         *
         * @return whether this line is the nonce line, which the caller drops
         */
        public synchronized boolean accept(String line) {
            if (!first) return false;
            first = false;
            seen = expected != null && expected.equals(line == null ? null : line.stripTrailing());
            return seen;
        }

        public synchronized boolean seen() {
            return seen;
        }

        /** {@code output} without its first line, when that is the nonce line. */
        public String strip(String output) {
            if (expected == null || output == null || !output.startsWith(expected)) return output;
            int end = expected.length();
            if (end == output.length()) return "";
            if (output.charAt(end) == '\n') return output.substring(end + 1);
            if (output.startsWith("\r\n", end)) return output.substring(end + 2);
            return output;
        }
    }
}
