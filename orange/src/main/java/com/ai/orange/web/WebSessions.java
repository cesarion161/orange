package com.ai.orange.web;

import com.ai.orange.config.ApiToken;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseCookie;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The web app's sign-in (steering-chats spec §8.2): the API token, once, buys a random session id
 * that travels only in the {@code orange_session} cookie ({@code HttpOnly; Secure; SameSite=Strict;
 * Path=/app; Max-Age} of {@link #IDLE}, so the phone's home-screen app stays signed in). Only its SHA-256 is stored; a session idle for {@link #IDLE} is gone. The id is never
 * logged, put in a URL or returned in a body.
 *
 * <p>The cookie is read only by {@link WebSessionFilter}, which runs only for {@code /app/api/**},
 * and only the {@code /app/api/**} rule of the security chain looks at what it found: everywhere
 * else the API token is the only way in.
 */
@Component
public class WebSessions {

    private static final Logger log = LoggerFactory.getLogger(WebSessions.class);

    public static final String COOKIE = "orange_session";
    public static final String PATH = "/app";
    /** A session unused for this long is gone. */
    public static final Duration IDLE = Duration.ofDays(30);
    /** A cookie is issued again when its session was last used longer ago than this. */
    public static final Duration RENEW_AFTER = Duration.ofDays(1);
    /** The request attribute {@link WebSessionFilter} sets when the request's cookie names a live session. */
    public static final String ATTRIBUTE = WebSessions.class.getName() + ".signedIn";

    private static final int ID_BYTES = 32;
    private static final int USER_AGENT_MAX = 300;

    private final SecureRandom random = new SecureRandom();
    private final WebSessionRepository repo;
    private final ApiToken apiToken;

    public WebSessions(WebSessionRepository repo, ApiToken apiToken) {
        this.repo = repo;
        this.apiToken = apiToken;
    }

    /**
     * A new session for the right API token, as the cookie that carries it; empty for a wrong one.
     * With no API token configured there is nothing to sign in to: empty as well (the caller answers
     * as for a success, without a cookie).
     */
    public Optional<ResponseCookie> signIn(String token, String userAgent) {
        if (!apiToken.matches(token)) return Optional.empty();
        byte[] bytes = new byte[ID_BYTES];
        random.nextBytes(bytes);
        String id = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        repo.insert(hash(id), userAgent == null ? null
                : userAgent.substring(0, Math.min(userAgent.length(), USER_AGENT_MAX)));
        log.info("web app: signed in");
        return Optional.of(cookie(id, IDLE));
    }

    /** A live session the request's cookie named; {@code renewed} is its cookie again when it is due. */
    public record Use(Optional<ResponseCookie> renewed) {}

    /**
     * Whether the request's cookie names a live session; marks it used. An expired one is deleted.
     * The browser keeps the cookie {@link #IDLE}, so once a session was last used more than
     * {@link #RENEW_AFTER} ago its cookie is issued again (same id), keeping the browser's expiry in
     * step with the server's sliding one at one {@code Set-Cookie} a day at most.
     */
    public Optional<Use> use(HttpServletRequest request) {
        Optional<String> id = id(request);
        if (id.isEmpty()) return Optional.empty();
        String hash = hash(id.get());
        Optional<OffsetDateTime> before = repo.use(hash, IDLE);
        if (before.isEmpty()) {
            repo.delete(hash);  // unknown, or idle too long: an expired row goes now rather than at the sweep
            return Optional.empty();
        }
        boolean due = before.get().isBefore(OffsetDateTime.now().minus(RENEW_AFTER));
        return Optional.of(new Use(due ? Optional.of(cookie(id.get(), IDLE)) : Optional.empty()));
    }

    /**
     * A check that the request's session is still live, for a stream that outlasts its request: it
     * stops being true once the user signs out or the session expires. Empty when the request names none.
     */
    public Optional<java.util.function.BooleanSupplier> liveness(HttpServletRequest request) {
        return id(request).map(WebSessions::hash).map(hash -> () -> repo.live(hash, IDLE));
    }

    /** Ends the request's session, if it names one; the cookie that clears it in the browser. */
    public ResponseCookie signOut(HttpServletRequest request) {
        id(request).ifPresent(id -> repo.delete(hash(id)));
        return cookie("", Duration.ZERO);
    }

    @Scheduled(fixedDelayString = "PT6H", initialDelayString = "PT5M")
    public void sweep() {
        int n = repo.deleteIdle(IDLE);
        if (n > 0) log.info("web app: {} idle sessions deleted", n);
    }

    private static ResponseCookie cookie(String value, Duration maxAge) {
        return ResponseCookie.from(COOKIE, value).httpOnly(true).secure(true).sameSite("Strict").path(PATH)
                .maxAge(maxAge).build();
    }

    private static Optional<String> id(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return Optional.empty();
        for (Cookie c : cookies) {
            if (COOKIE.equals(c.getName()) && c.getValue() != null && !c.getValue().isBlank()) {
                return Optional.of(c.getValue());
            }
        }
        return Optional.empty();
    }

    static String hash(String id) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
