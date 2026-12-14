package com.ai.orange.harness.container;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;

/**
 * The end of what a container's command printed, stdout and stderr together in the order they arrived, and
 * whether orange's entrypoint printed the container's nonce.
 *
 * <p>The entrypoint prints the nonce as the first line of <em>stderr</em> ({@code worker/entry}). The docker
 * client carries stdout and stderr on separate streams, with no order between them, so the nonce is looked for
 * on stderr alone, read on its own ({@link #readStderr}): a command that writes to stdout at once cannot push
 * it down. The nonce line is dropped from the text; everything else of both streams is kept.
 */
public final class ContainerOutput {

    /** A first line of stderr longer than this is the command's output, never a nonce line. */
    static final int FIRST_LINE_MAX = 1024;

    private final int max;
    private final StringBuilder buf = new StringBuilder();
    private final Nonce.Watch nonce;

    /**
     * @param max   how many characters of the end are kept
     * @param nonce the container's nonce; null = nothing to look for (a process on the host)
     */
    public ContainerOutput(int max, String nonce) {
        this.max = max;
        this.nonce = new Nonce.Watch(nonce);
    }

    /** Whether the first line of stderr was the container's nonce line. */
    public boolean nonceSeen() {
        return nonce.seen();
    }

    /** Reads stdout (or a merged stream) to its end. */
    public void readStdout(InputStream in) {
        read(in, false);
    }

    /** Reads stderr to its end; its first line is where the nonce is looked for. */
    public void readStderr(InputStream in) {
        read(in, true);
    }

    /** Starts reading both streams of {@code p} on threads of their own; join them before reading the text. */
    public Thread[] readBoth(Process p, String name) {
        return new Thread[]{
                Thread.ofVirtual().name(name + "-out").start(() -> readStdout(p.getInputStream())),
                Thread.ofVirtual().name(name + "-err").start(() -> readStderr(p.getErrorStream()))};
    }

    /** Waits up to {@code millis} for each reader. */
    public static void join(Thread[] readers, long millis) throws InterruptedException {
        for (Thread t : readers) t.join(millis);
    }

    private void read(InputStream in, boolean watchFirstLine) {
        char[] chunk = new char[8192];
        StringBuilder first = watchFirstLine ? new StringBuilder() : null;
        try (Reader r = new InputStreamReader(in, StandardCharsets.UTF_8)) {
            int n;
            while ((n = r.read(chunk)) != -1) {
                int from = 0;
                if (first != null) {
                    int nl = indexOf(chunk, n, '\n');
                    first.append(chunk, 0, nl < 0 ? n : nl);
                    if (nl < 0 && first.length() <= FIRST_LINE_MAX) continue;
                    if (nl < 0) {
                        // No line break in sight: the command's output, not a nonce line.
                        nonce.accept(null);
                        append(first, 0, first.length());
                        from = n;
                    } else {
                        if (!nonce.accept(first.toString())) append(first.append('\n'), 0, first.length());
                        from = nl + 1;
                    }
                    first = null;
                }
                append(chunk, from, n - from);
            }
        } catch (IOException ignored) {
            // the process went away; keep what was read
        }
        // Output that ended inside its first line.
        if (first != null && !nonce.accept(first.toString())) append(first, 0, first.length());
    }

    private synchronized void append(char[] c, int from, int len) {
        buf.append(c, from, len);
        trim();
    }

    private synchronized void append(CharSequence s, int from, int to) {
        buf.append(s, from, to);
        trim();
    }

    private void trim() {
        if (buf.length() > 2 * max) buf.delete(0, buf.length() - max);
    }

    private static int indexOf(char[] chunk, int to, char c) {
        for (int i = 0; i < to; i++) if (chunk[i] == c) return i;
        return -1;
    }

    /** The last {@code max} characters, the nonce line left out. */
    public synchronized String text() {
        return buf.length() <= max ? buf.toString() : buf.substring(buf.length() - max);
    }

    /** The text with {@code note} on its own last line, still within {@code max}. */
    public synchronized String withNote(String note) {
        String suffix = "\n" + note + "\n";
        String body = text();
        int room = Math.max(0, max - suffix.length());
        if (body.length() > room) body = body.substring(body.length() - room);
        return body + suffix;
    }
}
