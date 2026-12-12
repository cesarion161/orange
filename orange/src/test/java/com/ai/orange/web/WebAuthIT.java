package com.ai.orange.web;

import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.db.jooq.Tables.WEB_SESSIONS;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.mcp.RunTokens;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;
import org.jooq.JSONB;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.context.NestedTestConfiguration.EnclosingConfiguration;

/**
 * The web app's sign-in (steering-chats spec §8.2): the API token buys a cookie that is honoured on
 * {@code /app/api/**} only, writes there also need {@code X-Orange-Request: 1}, and only the
 * cookie's hash is stored.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "orange.api.token=t0ken")
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class WebAuthIT {

    @LocalServerPort int port;
    @Autowired DSLContext dsl;

    static final HttpClient HTTP = HttpClient.newHttpClient();

    /** One request; headers as name, value pairs. */
    static HttpResponse<String> send(int port, String method, String path, String body, String... headers)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) b.header("Content-Type", "application/json");
        for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> send(String method, String path, String body, String... headers) throws Exception {
        return send(port, method, path, body, headers);
    }

    static HttpResponse<String> login(int port, String token) throws Exception {
        return send(port, "POST", "/app/api/login", "{\"token\":\"" + token + "\"}", "X-Orange-Request", "1");
    }

    /** The {@code orange_session=<id>} pair of a login's cookie. */
    static String cookie(HttpResponse<?> login) {
        return login.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0].strip();
    }

    String loggedIn() throws Exception {
        HttpResponse<String> res = login(port, "t0ken");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(204);
        return cookie(res);
    }

    @Test
    void loginSetsAStrictCookie() throws Exception {
        HttpResponse<String> res = login(port, "t0ken");

        assertThat(res.statusCode()).isEqualTo(204);
        List<String> cookies = res.headers().allValues("Set-Cookie");
        assertThat(cookies).hasSize(1);
        List<String> parts = Arrays.stream(cookies.getFirst().split(";")).map(String::strip).toList();
        assertThat(parts.getFirst()).matches("orange_session=[A-Za-z0-9_-]{43}");
        // Kept 30 days, the session's idle limit, so the phone's home-screen app stays signed in.
        assertThat(parts.stream().filter(p -> p.startsWith("Expires=")).toList()).hasSize(1);
        assertThat(Set.copyOf(parts.subList(1, parts.size()).stream().filter(p -> !p.startsWith("Expires=")).toList()))
                .isEqualTo(Set.of("HttpOnly", "Secure", "SameSite=Strict", "Path=/app", "Max-Age=2592000"));
        assertThat(parts).hasSize(7);
        assertThat(send("GET", "/app/api/me", null, "Cookie", parts.getFirst()).statusCode()).isEqualTo(200);
    }

    @Test
    void wrongTokenRefused() throws Exception {
        HttpResponse<String> wrong = login(port, "t0ke");
        assertThat(wrong.statusCode()).isEqualTo(403);
        assertThat(wrong.headers().allValues("Set-Cookie")).isEmpty();
        assertThat(send("POST", "/app/api/login", "{}", "X-Orange-Request", "1").statusCode()).isEqualTo(403);
        assertThat(send("POST", "/app/api/login", "{\"token\":\"\"}", "X-Orange-Request", "1").statusCode())
                .isEqualTo(403);
    }

    @Test
    void cookieOnlyOnAppApi() throws Exception {
        String cookie = loggedIn();

        assertThat(send("GET", "/tasks", null, "Cookie", cookie).statusCode()).isEqualTo(403);
        assertThat(send("GET", "/steering/context", null, "Cookie", cookie).statusCode()).isEqualTo(403);
        assertThat(send("GET", "/attention", null, "Cookie", cookie).statusCode()).isEqualTo(403);
        assertThat(send("POST", "/mcp/steering", "{}", "Cookie", cookie, "X-Orange-Request", "1",
                "Accept", "application/json, text/event-stream").statusCode()).isEqualTo(403);
        assertThat(send("GET", "/app/api/chats", null, "Cookie", cookie).statusCode()).isEqualTo(200);
    }

    @Test
    void writeNeedsHeader() throws Exception {
        String cookie = loggedIn();

        assertThat(send("POST", "/app/api/chats", "{\"text\":\"hi\"}", "Cookie", cookie).statusCode()).isEqualTo(403);
        assertThat(send("POST", "/app/api/chats", "{\"text\":\"hi\"}", "Cookie", cookie, "X-Orange-Request", "0")
                .statusCode()).isEqualTo(403);
        assertThat(send("DELETE", "/app/api/chats/" + java.util.UUID.randomUUID(), null, "Cookie", cookie)
                .statusCode()).isEqualTo(403);
        assertThat(send("POST", "/app/api/logout", null, "Cookie", cookie).statusCode()).isEqualTo(403);
        // The bearer token does not stand in for the header either.
        assertThat(send("POST", "/app/api/chats", "{\"text\":\"hi\"}", "Authorization", "Bearer t0ken")
                .statusCode()).isEqualTo(403);
        // Signing in is a write too: a cross-site form cannot set the header.
        HttpResponse<String> noHeader = send("POST", "/app/api/login", "{\"token\":\"t0ken\"}");
        assertThat(noHeader.statusCode()).isEqualTo(403);
        assertThat(noHeader.headers().allValues("Set-Cookie")).isEmpty();
        // The session survived all of that.
        assertThat(send("GET", "/app/api/me", null, "Cookie", cookie).statusCode()).isEqualTo(200);
    }

    @Test
    void bearerAlsoWorks() throws Exception {
        assertThat(send("GET", "/app/api/me", null, "Authorization", "Bearer t0ken").statusCode()).isEqualTo(200);
        assertThat(send("GET", "/app/api/chats", null, "Authorization", "Bearer t0ken").statusCode()).isEqualTo(200);
        // Unauthenticated: 401 (the app signs in again); a refused bearer token: 403, as on the rest of the API.
        assertThat(send("GET", "/app/api/me", null).statusCode()).isEqualTo(401);
        assertThat(send("GET", "/app/api/chats", null).statusCode()).isEqualTo(401);
        assertThat(send("GET", "/app/api/chats", null, "Cookie", "orange_session=forged").statusCode())
                .isEqualTo(401);
        assertThat(send("GET", "/app/api/me", null, "Authorization", "Bearer wrong").statusCode()).isEqualTo(403);
        assertThat(send("GET", "/app/api/chats", null, "Authorization", "Bearer wrong").statusCode()).isEqualTo(403);
    }

    @Test
    void idleExpiry() throws Exception {
        String cookie = loggedIn();
        String hash = sha256(cookie.substring("orange_session=".length()));
        dsl.update(WEB_SESSIONS).set(WEB_SESSIONS.LAST_USED_AT, OffsetDateTime.now().minusDays(31))
                .where(WEB_SESSIONS.ID_HASH.eq(hash)).execute();

        assertThat(send("GET", "/app/api/me", null, "Cookie", cookie).statusCode()).isEqualTo(401);
        assertThat(dsl.fetchExists(WEB_SESSIONS, WEB_SESSIONS.ID_HASH.eq(hash))).isFalse();
    }

    @Test
    void useKeepsTheSessionAlive() throws Exception {
        String cookie = loggedIn();
        String hash = sha256(cookie.substring("orange_session=".length()));
        dsl.update(WEB_SESSIONS).set(WEB_SESSIONS.LAST_USED_AT, OffsetDateTime.now().minusDays(29))
                .where(WEB_SESSIONS.ID_HASH.eq(hash)).execute();

        assertThat(send("GET", "/app/api/me", null, "Cookie", cookie).statusCode()).isEqualTo(200);
        assertThat(dsl.select(WEB_SESSIONS.LAST_USED_AT).from(WEB_SESSIONS).where(WEB_SESSIONS.ID_HASH.eq(hash))
                .fetchOne(WEB_SESSIONS.LAST_USED_AT)).isAfter(OffsetDateTime.now().minusMinutes(1));
    }

    @Test
    void cookieRenewedOnUseAtMostDaily() throws Exception {
        String cookie = loggedIn();
        String hash = sha256(cookie.substring("orange_session=".length()));

        HttpResponse<String> fresh = send("GET", "/app/api/me", null, "Cookie", cookie);
        assertThat(fresh.statusCode()).isEqualTo(200);
        assertThat(fresh.headers().allValues("Set-Cookie")).isEmpty();

        dsl.update(WEB_SESSIONS).set(WEB_SESSIONS.LAST_USED_AT, OffsetDateTime.now().minusHours(25))
                .where(WEB_SESSIONS.ID_HASH.eq(hash)).execute();
        HttpResponse<String> dayLater = send("GET", "/app/api/chats", null, "Cookie", cookie);
        assertThat(dayLater.statusCode()).isEqualTo(200);
        List<String> renewed = dayLater.headers().allValues("Set-Cookie");
        assertThat(renewed).singleElement().satisfies(c -> {
            assertThat(c.split(";")[0].strip()).isEqualTo(cookie);  // the same session, kept 30 more days
            assertThat(c).contains("Max-Age=2592000").contains("HttpOnly").contains("Secure")
                    .contains("SameSite=Strict").contains("Path=/app");
        });

        // Once renewed, not again the same day.
        assertThat(send("GET", "/app/api/me", null, "Cookie", cookie).headers().allValues("Set-Cookie")).isEmpty();
    }

    @Test
    void cookieDoesNotOpenOtherSpellings() throws Exception {
        String cookie = loggedIn();

        for (String path : List.of("/app/api/../tasks", "/app/api/%2e%2e/tasks", "/app/api;x/chats",
                "/app/api/chats;x", "/APP/api/chats", "/app/API/chats", "/app//api/chats", "/app/api/%2e%2e/attention")) {
            int status = send("GET", path, null, "Cookie", cookie).statusCode();
            assertThat(status).as(path).isIn(400, 403);
        }
        assertThat(send("GET", "/app/api/chats", null, "Cookie", cookie).statusCode()).isEqualTo(200);
    }

    @Test
    void malformedLoginIsNotLogged(CapturedOutput output) throws Exception {
        HttpResponse<String> res = send("POST", "/app/api/login", "{\"token\":\"t0ken-SECRET-x7q", "X-Orange-Request", "1");

        assertThat(res.statusCode()).isEqualTo(400);
        assertThat(res.body()).doesNotContain("SECRET-x7q");
        assertThat(res.headers().allValues("Set-Cookie")).isEmpty();
        assertThat(output.getAll()).doesNotContain("SECRET-x7q");
    }

    @Test
    void logoutEndsSession() throws Exception {
        String cookie = loggedIn();

        HttpResponse<String> out = send("POST", "/app/api/logout", null, "Cookie", cookie, "X-Orange-Request", "1");

        assertThat(out.statusCode()).isEqualTo(204);
        assertThat(out.headers().firstValue("Set-Cookie").orElseThrow())
                .startsWith("orange_session=;").contains("Max-Age=0").contains("Path=/app");
        assertThat(send("GET", "/app/api/me", null, "Cookie", cookie).statusCode()).isEqualTo(401);
        assertThat(dsl.fetchExists(WEB_SESSIONS,
                WEB_SESSIONS.ID_HASH.eq(sha256(cookie.substring("orange_session=".length()))))).isFalse();
    }

    @Test
    void storedHashIsNotTheCookie() throws Exception {
        String cookie = loggedIn();
        String id = cookie.substring("orange_session=".length());

        List<String> stored = new ArrayList<>(dsl.select(WEB_SESSIONS.ID_HASH).from(WEB_SESSIONS)
                .fetch(WEB_SESSIONS.ID_HASH));
        assertThat(stored).contains(sha256(id)).doesNotContain(id);
        assertThat(stored.stream().collect(Collectors.joining())).doesNotContain(id);
    }

    @Test
    void theAppsPagesNeedNoSignIn() throws Exception {
        for (String path : List.of("/app/", "/app/login", "/app/c/" + java.util.UUID.randomUUID())) {
            HttpResponse<String> page = send("GET", path, null);
            assertThat(page.statusCode()).as(path).isEqualTo(200);
            assertThat(page.body()).as(path).contains("orange-app-test-index");
        }
        HttpResponse<String> bare = send("GET", "/app", null);
        assertThat(bare.statusCode()).isEqualTo(302);
        assertThat(bare.headers().firstValue("Location").orElse("")).endsWith("/app/");
        // Nothing else under /app is served without the rules saying so.
        assertThat(send("GET", "/app/index.html", null).statusCode()).isEqualTo(403);
    }

    static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    /** With no API token configured (local development) {@code /app/api/**} is open, like the rest. */
    @Nested
    @NestedTestConfiguration(EnclosingConfiguration.OVERRIDE)
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "orange.api.token=")
    @Import(TestcontainersConfiguration.class)
    class NoTokenConfigured {

        @LocalServerPort int openPort;
        @Autowired RunRepository runs;
        @Autowired DSLContext openDsl;  // this context's database, not the enclosing test's

        @Test
        void noTokenConfiguredIsOpen() throws Exception {
            assertThat(send(openPort, "GET", "/app/api/me", null).statusCode()).isEqualTo(200);
            assertThat(send(openPort, "GET", "/app/api/chats", null).statusCode()).isEqualTo(200);
            // Writes still want the header: an open orange on localhost is what a cross-site form would aim at.
            assertThat(send(openPort, "POST", "/app/api/chats", "{\"text\":\"hi\"}").statusCode()).isEqualTo(403);
            // Nothing to sign in to: no cookie.
            HttpResponse<String> login = login(openPort, "anything");
            assertThat(login.statusCode()).isEqualTo(204);
            assertThat(login.headers().allValues("Set-Cookie")).isEmpty();
        }

        @Test
        void aRunsTokenIsRefusedEvenWhenOpen() throws Exception {
            String token = RunTokens.newToken();
            Run run = runs.insertRunning(RunKind.CHAT, "chat", null, "w", Duration.ofMinutes(5),
                    JSONB.valueOf("{\"chat_id\":\"" + UUID.randomUUID() + "\"}"));
            runs.recordRoute(run.id(), "medium", "claude-sonnet-5-5", "medium", "claude-code", "subscription",
                    new BigDecimal("4"), null, RunTokens.hash(token), null);
            try {
                assertThat(send(openPort, "GET", "/app/api/chats", null, "Authorization", "Bearer " + token)
                        .statusCode()).isEqualTo(403);
                assertThat(send(openPort, "GET", "/app/api/stream", null, "Authorization", "Bearer " + token)
                        .statusCode()).isEqualTo(403);
                assertThat(send(openPort, "POST", "/app/api/chats", "{\"text\":\"hi\"}", "Authorization",
                        "Bearer " + token, "X-Orange-Request", "1").statusCode()).isEqualTo(403);
                // Any other bearer is no run's: open, as without one.
                assertThat(send(openPort, "GET", "/app/api/chats", null, "Authorization", "Bearer whatever")
                        .statusCode()).isEqualTo(200);
            } finally {
                openDsl.deleteFrom(RUNS).where(RUNS.ID.eq(run.id())).execute();
            }
        }
    }
}
