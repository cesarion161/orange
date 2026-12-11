package com.ai.orange.config;

import com.ai.orange.github.GithubProperties;
import com.ai.orange.mcp.SteeringCaller;
import com.ai.orange.run.RunRepository;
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
                                                   RunRepository runs) throws Exception {
        // Decided inside the chain, on the path Spring Security matched, so no spelling of the path
        // (percent-encoding, a trailing slash) gets around the token.
        AuthorizationManager<RequestAuthorizationContext> hasApiToken =
                (authentication, context) -> new AuthorizationDecision(apiToken.allows(context.getRequest()));
        // The steering tools also take a running chat run's own token (and only there). Looked at
        // first, so a chat run is its chat even while no API token is configured; the caller rides
        // on as a request attribute into the MCP context (SteeringMcpConfig).
        AuthorizationManager<RequestAuthorizationContext> steering = (authentication, context) -> {
            HttpServletRequest request = context.getRequest();
            var chat = SteeringCaller.fromRunToken(request, runs);
            if (chat.isPresent()) {
                request.setAttribute(SteeringCaller.ATTRIBUTE, chat.get());
                return new AuthorizationDecision(true);
            }
            request.removeAttribute(SteeringCaller.ATTRIBUTE);
            return new AuthorizationDecision(apiToken.allows(request));
        };
        http
                .csrf(csrf -> csrf.disable())  // we expose no browser forms; all writes are HMAC- or token-authenticated
                .authorizeHttpRequests(auth -> auth
                        // Probes, and the endpoints that authenticate themselves
                        .requestMatchers("/actuator/health", "/actuator/info").permitAll()
                        .requestMatchers("/api/ready", "/api/status").permitAll()  // liveness pings: no data
                        .requestMatchers("/webhooks/github").permitAll()  // HMAC filter authenticates instead
                        .requestMatchers("/mcp/worker").permitAll()       // WorkerTokenFilter authenticates (per-run bearer token)
                        .requestMatchers("/error").permitAll()             // Tomcat forwards here on sendError(); must not denyAll
                        .requestMatchers("/brief/*").permitAll()  // one brief: its page key or the API token, checked by BriefPageController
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
                .httpBasic(httpBasic -> httpBasic.disable())
                .formLogin(formLogin -> formLogin.disable());
        return http.build();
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
