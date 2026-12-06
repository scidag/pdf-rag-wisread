package com.wisread.config;

import com.wisread.tenant.WorkspaceContextInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Web MVC 配置：注册 Workspace 上下文拦截器。
 * 认证端点、探活与错误页无需租户上下文，予以排除。
 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private final WorkspaceContextInterceptor workspaceContextInterceptor;

    public WebMvcConfig(WorkspaceContextInterceptor workspaceContextInterceptor) {
        this.workspaceContextInterceptor = workspaceContextInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(workspaceContextInterceptor)
                .addPathPatterns("/api/v1/**")
                .excludePathPatterns(
                        "/api/v1/auth/**",
                        "/api/v1/health"
                );
    }
}
