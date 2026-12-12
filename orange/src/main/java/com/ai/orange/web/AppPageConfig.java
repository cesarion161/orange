package com.ai.orange.web;

import java.io.IOException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;
import org.springframework.web.servlet.resource.PathResourceResolver;

/**
 * Serves the web app (steering-chats spec §8.6): {@code /app/**} from {@code classpath:/static/app/},
 * where the build puts the SPA. Any other path under {@code /app/} is one of the app's own routes
 * ({@code /app/c/<id>}, {@code /app/login}) and gets {@code index.html}, except under {@code api/}
 * (an unknown API path is a 404, not a page) and {@code assets/} (a missing file is a 404, not HTML).
 * Which of these paths are reachable at all is {@code SecurityConfig}'s.
 */
@Configuration
public class AppPageConfig implements WebMvcConfigurer {

    static final String LOCATION = "classpath:/static/app/";
    static final String INDEX = "static/app/index.html";

    /** {@code /app/} itself, which the resource handler leaves alone (an empty path is no file). */
    @Bean
    public RouterFunction<ServerResponse> appIndex() {
        return RouterFunctions.route().GET("/app/", request -> {
            Resource index = new ClassPathResource(INDEX);
            if (!index.exists()) return ServerResponse.notFound().build();
            return ServerResponse.ok().contentType(MediaType.TEXT_HTML).body(index);
        }).build();
    }

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addRedirectViewController("/app", "/app/");
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/app/**").addResourceLocations(LOCATION)
                .resourceChain(true)
                .addResolver(new PathResourceResolver() {
                    @Override
                    protected Resource getResource(String resourcePath, Resource location) throws IOException {
                        Resource found = resourcePath.isEmpty() ? null : super.getResource(resourcePath, location);
                        if (found != null) return found;
                        if (resourcePath.equals("api") || resourcePath.startsWith("api/")
                                || resourcePath.startsWith("assets/")) {
                            return null;
                        }
                        return super.getResource("index.html", location);
                    }
                });
    }
}
