package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceAccessInterceptor;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContextResolver;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.PathResourceResolver;
import org.springframework.web.servlet.resource.ResourceResolverChain;

/**
 * Serves the web console from {@code classpath:/static/} with a single-page-app fallback: a GET for a path that is
 * not an API or health path, has no file extension and accepts HTML gets {@code index.html}. Under {@code /w/} a dot
 * is part of a topic or group name (orders.dlq), not an extension.
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final WorkspaceAccessInterceptor accessInterceptor;
    private final WorkspaceContextResolver contextResolver;

    public WebConfig(WorkspaceAccessInterceptor accessInterceptor, WorkspaceContextResolver contextResolver) {
        this.accessInterceptor = accessInterceptor;
        this.contextResolver = contextResolver;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(accessInterceptor).addPathPatterns("/api/**");
    }

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(contextResolver);
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/**")
                .addResourceLocations("classpath:/static/")
                .resourceChain(false)
                .addResolver(new SpaFallbackResolver());
    }

    static final class SpaFallbackResolver extends PathResourceResolver {

        @Override
        protected Resource resolveResourceInternal(
                HttpServletRequest request, String requestPath, List<? extends Resource> locations,
                ResourceResolverChain chain) {
            Resource resource = super.resolveResourceInternal(request, requestPath, locations, chain);
            if (resource != null || request == null || !isSpaRoute(requestPath, request.getHeader("Accept"))) {
                return resource;
            }
            Resource index = new ClassPathResource("static/index.html");
            return index.exists() ? index : null;
        }

        static boolean isSpaRoute(String path, String accept) {
            String p = path.startsWith("/") ? path.substring(1) : path;
            if (p.equals("api") || p.startsWith("api/") || p.equals("health") || p.startsWith("health/")) {
                return false;
            }
            String last = p.substring(p.lastIndexOf('/') + 1);
            return (p.startsWith("w/") || last.indexOf('.') < 0) && accept != null && accept.contains("text/html");
        }
    }
}
