package com.ai.orange.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The web app's part of the security chain, for {@code /app/api/**} only (matched as the chain's
 * own rules match it): a write without {@code X-Orange-Request: 1} is refused, sign-in included,
 * since a cross-site form cannot set the header; and the {@code orange_session} cookie, when it
 * names a live session, is noted in {@link WebSessions#ATTRIBUTE} for the {@code /app/api/**}
 * rule. Nowhere else is the cookie read.
 *
 * <p>Built by {@code SecurityConfig} and not a bean, so Boot does not register it a second time as
 * a servlet filter of its own.
 */
public final class WebSessionFilter extends OncePerRequestFilter {

    public static final String API = "/app/api/**";
    public static final String WRITE_HEADER = "X-Orange-Request";

    private static final Set<String> SAFE = Set.of("GET", "HEAD", "OPTIONS", "TRACE");
    public static final RequestMatcher APP_API_MATCHER = PathPatternRequestMatcher.withDefaults().matcher(API);

    private final WebSessions sessions;

    public WebSessionFilter(WebSessions sessions) {
        this.sessions = sessions;
    }

    /** Whether a request may write: a safe method, or the header the app sends with every write. */
    public static boolean writeAllowed(HttpServletRequest request) {
        return SAFE.contains(request.getMethod()) || "1".equals(request.getHeader(WRITE_HEADER));
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !APP_API_MATCHER.matches(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        request.removeAttribute(WebSessions.ATTRIBUTE);
        if (!writeAllowed(request)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json");
            response.getWriter().write("{\"error\":\"a write needs the header " + WRITE_HEADER + ": 1\"}");
            return;
        }
        sessions.use(request).ifPresent(use -> {
            request.setAttribute(WebSessions.ATTRIBUTE, Boolean.TRUE);
            use.renewed().ifPresent(c -> response.addHeader(HttpHeaders.SET_COOKIE, c.toString()));
        });
        chain.doFilter(request, response);
    }
}
