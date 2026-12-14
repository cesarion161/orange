package com.ai.orange.harness;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import com.ai.orange.harness.container.Nonce;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Supervises one harness process: feeds the prompt on stdin, turns stdout lines into events,
 * keeps raw copies of stdout and stderr in the run directory, and kills the whole process tree
 * on request.
 *
 * <p>For a run in a container the process is the docker client. The client's end is not the
 * container's (a kill of the client, a client that lost its daemon or its stdout), so such a
 * handle is started with an {@code alsoKill} that removes the container: at every kill, and
 * whenever the process has ended, before its exit is reported.
 */
public final class ProcessRunHandle implements RunHandle {

    private static final Logger log = LoggerFactory.getLogger(ProcessRunHandle.class);
    /** After the process exits, how long to wait for its output to drain (a stray grandchild may hold the pipe). */
    private static final long DRAIN_TIMEOUT_SECONDS = 10;
    /** After a killed process has exited, when {@code alsoKill} runs a last time. */
    private static final Duration LAST_KILL_AFTER = Duration.ofSeconds(5);

    private final Process process;
    private final Runnable alsoKill;
    private final Nonce.Watch nonce;
    private final CompletableFuture<RunExit> exit = new CompletableFuture<>();
    private final AtomicReference<String> killReason = new AtomicReference<>();
    private final AtomicReference<RunEvent.Result> lastResult = new AtomicReference<>();

    private ProcessRunHandle(Process process, Runnable alsoKill, String nonce) {
        this.process = process;
        this.alsoKill = alsoKill;
        this.nonce = new Nonce.Watch(nonce);
    }

    /**
     * Starts {@code pb} and supervises it.
     *
     * @param stdin  written to the child's stdin, which is then closed
     * @param runDir receives {@code stream.jsonl} (stdout) and {@code stderr.log}
     * @param parser turns one stdout line into events
     * @param redact applied to every stdout and stderr line before it is written to disk or parsed,
     *               so credentials the agent echoes (e.g. by running {@code env}) never leave the process
     */
    public static ProcessRunHandle start(ProcessBuilder pb, String stdin, Path runDir,
                                         Function<String, List<RunEvent>> parser,
                                         Consumer<RunEvent> sink, UnaryOperator<String> redact) throws IOException {
        return start(pb, stdin, runDir, parser, sink, redact, null);
    }

    /**
     * As {@link #start(ProcessBuilder, String, Path, Function, Consumer, UnaryOperator)}, for a
     * process whose work outlives it when it is killed (a docker client and its container).
     *
     * @param alsoKill ends what the end of the process does not; may be null. It runs at every
     *                 {@link #kill} and whenever the process has exited, killed or not (a docker
     *                 client can end without its container), and after a kill a last time a few
     *                 seconds later: a kill can arrive before the work has started. It must be
     *                 safe to repeat, and to run when there is nothing left to end
     */
    public static ProcessRunHandle start(ProcessBuilder pb, String stdin, Path runDir,
                                         Function<String, List<RunEvent>> parser,
                                         Consumer<RunEvent> sink, UnaryOperator<String> redact,
                                         Runnable alsoKill) throws IOException {
        return start(pb, stdin, runDir, parser, sink, redact, alsoKill, null);
    }

    /**
     * As above, for a container whose entrypoint prints {@code nonce} as the first line of its stderr:
     * that line is read here ({@link #nonceSeen}) and dropped, before redaction, the copy on disk and the sink.
     */
    public static ProcessRunHandle start(ProcessBuilder pb, String stdin, Path runDir,
                                         Function<String, List<RunEvent>> parser,
                                         Consumer<RunEvent> sink, UnaryOperator<String> redact,
                                         Runnable alsoKill, String nonce) throws IOException {
        Files.createDirectories(runDir);
        Process process = pb.start();
        ProcessRunHandle handle = new ProcessRunHandle(process, alsoKill, nonce);
        handle.supervise(stdin, runDir, parser, sink, redact);
        return handle;
    }

    private void supervise(String stdin, Path runDir, Function<String, List<RunEvent>> parser,
                           Consumer<RunEvent> sink, UnaryOperator<String> redact) {
        Thread.ofVirtual().name("run-stdin-" + process.pid()).start(() -> writeStdin(stdin));

        Thread stdout = Thread.ofVirtual().name("run-stdout-" + process.pid()).start(() ->
                pump(process.getInputStream(), runDir.resolve("stream.jsonl"), redact, raw -> false, line -> {
                    for (RunEvent event : parser.apply(line)) {
                        if (event instanceof RunEvent.Result r) lastResult.set(r);
                        deliver(sink, event);
                    }
                }));
        Thread stderr = Thread.ofVirtual().name("run-stderr-" + process.pid()).start(() ->
                pump(process.getErrorStream(), runDir.resolve("stderr.log"), redact, nonce::accept,
                        line -> deliver(sink, new RunEvent.Stderr(line))));

        Thread.ofVirtual().name("run-wait-" + process.pid()).start(() -> {
            try {
                int code = process.waitFor();
                // Before the exit is reported: whoever waits for it reads what the run left behind, and
                // then deletes it. However the process ended, nothing it started may still be at work there.
                if (killReason.get() != null) alsoKillAgain();
                else alsoKill();
                stdout.join(TimeUnit.SECONDS.toMillis(DRAIN_TIMEOUT_SECONDS));
                stderr.join(TimeUnit.SECONDS.toMillis(DRAIN_TIMEOUT_SECONDS));
                exit.complete(new RunExit(code, killReason.get(), lastResult.get()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                exit.completeExceptionally(e);
            }
        });
    }

    private void writeStdin(String stdin) {
        try (OutputStream out = process.getOutputStream()) {
            if (stdin != null) out.write(stdin.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            // The child exited or closed stdin before reading it all; its exit code will say why.
            log.debug("stdin write to pid {} ended early: {}", process.pid(), e.getMessage());
        }
    }

    /** @param drop sees each raw line first, in order; a line it takes is neither written nor delivered */
    private static void pump(InputStream in, Path copy, UnaryOperator<String> redact, Predicate<String> drop,
                             Consumer<String> onLine) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
             BufferedWriter writer = Files.newBufferedWriter(copy, StandardCharsets.UTF_8,
                     StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            String raw;
            while ((raw = reader.readLine()) != null) {
                if (drop.test(raw)) continue;
                String line = redact.apply(raw);
                writer.write(line);
                writer.newLine();
                writer.flush();
                onLine.accept(line);
            }
        } catch (IOException e) {
            log.debug("output pump for {} stopped: {}", copy.getFileName(), e.getMessage());
        }
    }

    private static void deliver(Consumer<RunEvent> sink, RunEvent event) {
        try {
            sink.accept(event);
        } catch (RuntimeException e) {
            log.warn("run event sink threw on {}: {}", event.getClass().getSimpleName(), e.toString());
        }
    }

    @Override
    public CompletableFuture<RunExit> exit() {
        return exit;
    }

    @Override
    public void kill(String reason) {
        killReason.compareAndSet(null, reason);
        alsoKill();
        // Children first: once the parent dies they are re-parented and no longer its descendants.
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    private void alsoKill() {
        if (alsoKill == null) return;
        try {
            alsoKill.run();
        } catch (RuntimeException e) {
            log.warn("pid {}: could not end what the process started: {}", process.pid(), e.toString());
        }
    }

    /** The kill may have come before the work existed: once more now that the process is gone, and once later. */
    private void alsoKillAgain() {
        if (alsoKill == null) return;
        alsoKill();
        Thread.ofVirtual().name("run-kill-" + process.pid()).start(() -> {
            try {
                Thread.sleep(LAST_KILL_AFTER);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            alsoKill();
        });
    }

    @Override
    public boolean nonceSeen() {
        return nonce.seen();
    }

    @Override
    public boolean isAlive() {
        return process.isAlive();
    }

    @Override
    public long pid() {
        return process.pid();
    }
}
