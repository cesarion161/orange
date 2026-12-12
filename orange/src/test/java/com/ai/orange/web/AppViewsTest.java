package com.ai.orange.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** The chat list's one-line preview: the first line of the last message, without markdown's markers. */
class AppViewsTest {

    @Test
    void plainLinesStayAsTheyAre() {
        assertThat(AppViews.lastLine("first line\nsecond")).isEqualTo("first line");
        assertThat(AppViews.lastLine("orange_status: 2 running, a_b * c")).isEqualTo("orange_status: 2 running, a_b * c");
        assertThat(AppViews.lastLine(null)).isNull();
    }

    @Test
    void markdownMarkersGo() {
        assertThat(AppViews.lastLine("**Title** and __more__")).isEqualTo("Title and more");
        assertThat(AppViews.lastLine("## Plan for *today*")).isEqualTo("Plan for today");
        assertThat(AppViews.lastLine("- run `./gradlew test` first")).isEqualTo("run ./gradlew test first");
        assertThat(AppViews.lastLine("> quoted ~~gone~~")).isEqualTo("quoted gone");
        assertThat(AppViews.lastLine("1. see [the brief](https://x/brief/1) and ![chart](c.png)"))
                .isEqualTo("see the brief and chart");
        assertThat(AppViews.lastLine("```java\nint x;\n```")).isEqualTo("int x;");
    }

    @Test
    void theLineIsBounded() {
        assertThat(AppViews.lastLine("**" + "x".repeat(500) + "**")).hasSize(AppViews.LAST_LINE_MAX);
    }
}
