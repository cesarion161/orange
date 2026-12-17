package com.ai.orange.harness;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.stream.Stream;
import javax.tools.ToolProvider;

/**
 * Test utility: the command prefix that launches the fake Claude Code
 * ({@code src/test/resources/fake-claude/FakeClaude.java}) on the test JVM's own {@code java} binary.
 * Plug it into {@code orange.harness.claude-code.command}. The program is compiled once per test JVM:
 * starting it from its source compiles it every time, about 1.5 s of CPU per start, which on a small
 * machine is longer than some tests give a whole run.
 */
public final class FakeClaude {

    private static volatile Path classes;

    private FakeClaude() {}

    public static List<String> command() {
        String java = ProcessHandle.current().info().command().orElse("java");
        return List.of(java, "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-cp", classes().toString(), "FakeClaude");
    }

    /**
     * Points a Spring test context at the fake: {@code runRoot} for run files, the fake's command,
     * and a dummy subscription token.
     */
    public static void register(org.springframework.test.context.DynamicPropertyRegistry r, Path runRoot) {
        r.add("orange.harness.run-root", runRoot::toString);
        r.add("orange.billing.subscription-token", () -> "test-plan-token");
        List<String> command = command();
        for (int i = 0; i < command.size(); i++) {
            String value = command.get(i);
            r.add("orange.harness.claude-code.command[" + i + "]", () -> value);
        }
    }

    /** The directory with the compiled fake, made on first use and deleted when the test JVM ends. */
    private static Path classes() {
        if (classes == null) {
            synchronized (FakeClaude.class) {
                if (classes == null) classes = compile();
            }
        }
        return classes;
    }

    private static Path compile() {
        try (InputStream in = FakeClaude.class.getResourceAsStream("/fake-claude/FakeClaude.java")) {
            if (in == null) throw new IllegalStateException("fake-claude/FakeClaude.java not on the test classpath");
            Path dir = Files.createTempDirectory("fake-claude-");
            dir.toFile().deleteOnExit();
            Path file = dir.resolve("FakeClaude.java");
            Files.copy(in, file, StandardCopyOption.REPLACE_EXISTING);
            ByteArrayOutputStream said = new ByteArrayOutputStream();
            int exit = ToolProvider.getSystemJavaCompiler().run(null, said, said, "-d", dir.toString(), file.toString());
            if (exit != 0) throw new IllegalStateException("FakeClaude.java does not compile: " + said);
            try (Stream<Path> files = Files.list(dir)) {
                files.forEach(f -> f.toFile().deleteOnExit());
            }
            return dir;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
