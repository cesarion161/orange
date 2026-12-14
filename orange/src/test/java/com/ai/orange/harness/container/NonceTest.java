package com.ai.orange.harness.container;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class NonceTest {

    @Test
    void freshIsSixteenHexAndNeverRepeats() {
        assertThat(Nonce.fresh()).matches("[0-9a-f]{16}").isNotEqualTo(Nonce.fresh());
    }

    @Test
    void firstLineOnly() {
        String n = Nonce.fresh();
        Nonce.Watch late = new Nonce.Watch(n);
        late.accept("something else");
        late.accept(Nonce.line(n));
        assertThat(late.seen()).isFalse();

        Nonce.Watch first = new Nonce.Watch(n);
        assertThat(first.accept(Nonce.line(n))).isTrue();
        assertThat(first.seen()).isTrue();
    }

    @Test
    void anotherContainersNonceIsNotThisOnes() {
        Nonce.Watch w = new Nonce.Watch("aaaa");
        w.accept(Nonce.line("bbbb"));
        assertThat(w.seen()).isFalse();
    }

    @Test
    void stripRemovesOnlyTheFirstLine() {
        Nonce.Watch w = new Nonce.Watch("aaaa");
        assertThat(w.strip("orange-entry aaaa\nhello\norange-entry aaaa\n")).isEqualTo("hello\norange-entry aaaa\n");
        assertThat(w.strip("orange-entry aaaa")).isEmpty();
        assertThat(w.strip("hello\norange-entry aaaa\n")).isEqualTo("hello\norange-entry aaaa\n");
    }
}
