package com.ai.orange.config;

import com.ai.orange.github.GithubProperties;
import com.ai.orange.mcp.RunTokens;
import com.ai.orange.mcp.SteeringAccess;
import com.ai.orange.run.RunRepository;
import com.ai.orange.web.WebSessionFilter;
import com.ai.orange.web.WebSessions;
import com.ai.orange.webhook.GithubWebhookHmacFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    public GithubWebhookHmacFilter githubWebhookHmacFilter(GithubProperties props) {
        return new GithubWebhookHmacFilter(props);
    }

    @Bean
    public ApiToken apiToken(@Value("${orange.api.token:}") String token) {
        return new ApiToken(token);
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   GithubWebhookHmacFilter hmacFilter,
                                                   ApiToken apiToken,
                                                   RunNetworkGuard runNetworkGuard,
                                                   RunRepository runs,
                                                   WebSessions webSessions) throws Exception {
        // Decided inside the chain, on the path Spring Security matched, so no spelling of the path
        // (percent-encoding, a trailing slash) gets around the token.
        AuthorizationManager<RequestAuthorizationContext> hasApiToken =
                (authentication, context) -> new AuthorizationDecision(apiToken.allows(context.getRequest()));
        // The steering tools also take a running chat run's own token (and only there), and refuse
        // every other run's token even with no API token configured (SteeringAccess).
        SteeringAccess steeringAccess = new SteeringAccess(apiToken, runs);
        AuthorizationManager<RequestAuthorizationContext> steering =
                (authentication, context) -> new AuthorizationDecision(steeringAccess.allows(context.getRequest()));
        // The web app's JSON API: the API token, or the cookie of a live web session that
        // WebSessionFilter (run for /app/api/** only) found. Only this rule reads what it found, so the
        // cookie opens nothing else. A chat run's token is neither, so it is refused here.
        // With no API token configured the app is open, but a run's token is still never the user
        // (as on /mcp/steering): a request that presents one is refused.
        AuthorizationManager<RequestAuthorizationContext> appApi = (authentication, context) -> {
            HttpServletRequest request = context.getRequest();
            if (!WebSessionFilter.writeAllowed(request)) return new AuthorizationDecision(false);
            if (Boolean.TRUE.equals(request.getAttribute(WebSessions.ATTRIBUTE))) return new AuthorizationDecision(true);
            if (apiToken.configured()) return new AuthorizationDecision(apiToken.allows(request));
            boolean runToken = RunTokens.bearer(request).map(t -> runs.existsByTokenHash(RunTokens.hash(t))).orElse(false);
            return new AuthorizationDecision(!runToken);
        };
        http
                // No browser forms: writes are HMAC- or token-authenticated, and the web app's cookie writes
                // also need X-Orange-Request: 1, which a cross-site form cannot send (WebSessionFilter).
                .csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        // Probes, and the endpoints that authenticate themselves
                        .requestMatchers("/actuator/health", "/actuator/info").permitAll()
                        .requestMatchers("/api/ready", "/api/status").permitAll()  // liveness pings: no data
                        .requestMatchers("/webhooks/github").permitAll()  // HMAC filter authenticates instead
                        .requestMatchers("/mcp/worker").permitAll()       // WorkerTokenFilter authenticates (per-run bearer token)
                        .requestMatchers("/error").permitAll()             // Tomcat forwards here on sendError(); must not denyAll
                        .requestMatchers("/brief/*").permitAll()  // one brief: its page key or the API token, checked by BriefPageController
                        // The web app's pages are static files with nothing of the user's in them;
                        // what they show comes from /app/api/**.
                        .requestMatchers("/app", "/app/", "/app/assets/**", "/app/manifest.webmanifest",
                                "/app/icons/**", "/app/c/**", "/app/login").permitAll()
                        // Sign-in takes the API token itself; sign-out only ends the session its cookie names.
                        // Both are writes, which WebSessionFilter holds to the X-Orange-Request header.
                        .requestMatchers("/app/api/login", "/app/api/logout").permitAll()
                        .requestMatchers(WebSessionFilter.API).access(appApi)
                        // Everything else is the operator's, and wants the API token when orange.api.token is set.
                        // Behind tailscale serve every request comes from 127.0.0.1, so the address proves nothing.
                        .requestMatchers("/actuator/**").access(hasApiToken)
                        .requestMatchers("/tasks", "/tasks/**").access(hasApiToken)
                        .requestMatchers("/plans", "/plans/**").access(hasApiToken)
                        .requestMatchers("/dispatch", "/dispatch/**").access(hasApiToken)
                        .requestMatchers("/scheduler", "/scheduler/**").access(hasApiToken)
                        .requestMatchers("/runs/**").access(hasApiToken)
                        .requestMatchers("/events/**").access(hasApiToken)           // live narration feed
                        .requestMatchers("/sessions", "/sessions/**").access(hasApiToken)
                        .requestMatchers("/attention", "/attention/**").access(hasApiToken)
                        .requestMatchers("/mcp/steering").access(steering)  // or a running chat run's token
                        .requestMatchers("/steering", "/steering/**").access(hasApiToken)  // the steering tab's start context
                        .requestMatchers("/brief").access(hasApiToken)  // the latest brief
                        .requestMatchers("/dev-envs", "/dev-envs/**").access(hasApiToken)
                        .requestMatchers("/health/**").access(hasApiToken)
                        .anyRequest().denyAll()
                )
                // First of the two: a run's request is refused before anything else looks at it.
                .addFilterBefore(runsReachOnlyTheWorkerMcp(runNetworkGuard), UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(hmacFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(new WebSessionFilter(webSessions), UsernamePasswordAuthenticationFilter.class)
                .exceptionHandling(e -> e.authenticationEntryPoint(refusal()))
                // Nothing here signs in through the servlet session: a refusal must not leave a JSESSIONID.
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .httpBasic(httpBasic -> httpBasic.disable())
                .formLogin(formLogin -> formLogin.disable());
        return http.build();
    }

    /**
     * How a request without access is refused: 403, as everywhere in orange, except on the web app's
     * API when the request brought no bearer token: 401 there, which the app answers by signing in
     * again (no cookie, or one whose session ended). A refused bearer token stays 403.
     */
    private static AuthenticationEntryPoint refusal() {
        return (request, response, e) -> {
            boolean signIn = WebSessionFilter.APP_API_MATCHER.matches(request) && request.getHeader("Authorization") == null;
            response.sendError(signIn ? HttpServletResponse.SC_UNAUTHORIZED : HttpServletResponse.SC_FORBIDDEN);
        };
    }

    /**
     * A contained run's requests end here unless they ask for {@code /mcp/worker}, before any of the
     * open operator endpoints above is matched. Built here and not a bean, so Boot does not register
     * it a second time as a servlet filter of its own.
     */
    private static OncePerRequestFilter runsReachOnlyTheWorkerMcp(RunNetworkGuard guard) {
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                            FilterChain chain) throws ServletException, IOException {
                String refusal = guard.refusal(request);
                if (refusal != null) {
                    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    response.setContentType("application/json");
                    response.getWriter().write("{\"error\":\"" + refusal + "\"}");
                    return;
                }
                chain.doFilter(request, response);
            }
        };
    }
}
