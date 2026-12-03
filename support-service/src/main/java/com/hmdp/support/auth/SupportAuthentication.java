package com.hmdp.support.auth;

import jakarta.servlet.http.*;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.*;

@Configuration
public class SupportAuthentication implements WebMvcConfigurer {
    public static final String ACTOR_ATTRIBUTE="support.authenticatedActor";
    private final BusinessIdentity identity;
    public SupportAuthentication(BusinessIdentity identity) { this.identity=identity; }
    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override public boolean preHandle(HttpServletRequest request,HttpServletResponse response,Object handler) {
                request.setAttribute(ACTOR_ATTRIBUTE,identity.authenticate(request.getHeader("Authorization"))); return true;
            }
        }).addPathPatterns("/api/**").excludePathPatterns("/api/health");
    }
    public static Actor actor(HttpServletRequest request) {
        Object value=request.getAttribute(ACTOR_ATTRIBUTE);
        if(!(value instanceof Actor actor)) throw new IllegalStateException("Authenticated actor missing");
        return actor;
    }
}
