package com.ai.orange.harness.container;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ContainerOutputTest {

    static ByteArrayInputStream in(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void stdoutThatArrivesFirstDoesNotHideTheNonceOnStderr() {
        ContainerOutput out = new ContainerOutput(100_000, "abcd");
        out.readStdout(in("x".repeat(50_000) + "\nout-end\n"));
        out.readStderr(in(Nonce.line("abcd") + "\nerr-end\n"));

        assertThat(out.nonceSeen()).isTrue();
        assertThat(out.text()).endsWith("out-end\nerr-end\n").doesNotContain("orange-entry");
    }

    @Test
    void theNonceCountsOnlyAsTheFirstLineOfStderr() {
        ContainerOutput onStdout = new ContainerOutput(1000, "abcd");
        onStdout.readStdout(in(Nonce.line("abcd") + "\n"));
        onStdout.readStderr(in("docker: Error response from daemon\n"));
        assertThat(onStdout.nonceSeen()).isFalse();
        assertThat(onStdout.text()).contains("docker: Error");

        ContainerOutput second = new ContainerOutput(1000, "abcd");
        second.readStderr(in("first\n" + Nonce.line("abcd") + "\n"));
        assertThat(second.nonceSeen()).isFalse();
        assertThat(second.text()).isEqualTo("first\n" + Nonce.line("abcd") + "\n");
    }

    @Test
    void aLongFirstLineWithoutABreakIsOutput() {
        ContainerOutput out = new ContainerOutput(10_000, "abcd");
        String line = "y".repeat(ContainerOutput.FIRST_LINE_MAX + 10);
        out.readStderr(in(line));
        assertThat(out.nonceSeen()).isFalse();
        assertThat(out.text()).isEqualTo(line);
    }

    @Test
    void withoutANonceNothingIsDropped() {
        ContainerOutput out = new ContainerOutput(1000, null);
        out.readStdout(in("orange-entry x\nhello\n"));
        assertThat(out.nonceSeen()).isFalse();
        assertThat(out.text()).isEqualTo("orange-entry x\nhello\n");
    }

    @Test
    void onlyTheEndIsKept() {
        ContainerOutput out = new ContainerOutput(10, null);
        out.readStdout(in("0123456789abcdefghij"));
        assertThat(out.text()).isEqualTo("abcdefghij");
        assertThat(out.withNote("n")).isEqualTo("defghij\nn\n");
    }
}
