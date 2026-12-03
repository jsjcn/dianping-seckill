package com.hmdp.support;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import javax.servlet.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Service credential never comes from the model or browser. Delegated owner is server-side only. */
@Component
public class SupportBridgeAuthentication implements HandlerInterceptor {
    private final String token;
    public SupportBridgeAuthentication(@Value("${support.bridge-token:${BUSINESS_INTERNAL_TOKEN:}}") String token) { this.token=token; }
    @Override public boolean preHandle(HttpServletRequest request,HttpServletResponse response,Object handler) throws Exception {
        String supplied=request.getHeader("X-Support-Service-Token");
        if(token.length()<32 || supplied==null || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),supplied.getBytes(StandardCharsets.UTF_8))) {
            response.setStatus(401); response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":\"SERVICE_AUTH_REQUIRED\"}"); return false;
        }
        return true;
    }
    public static long owner(HttpServletRequest request) {
        String value=request.getHeader("X-Support-User-Id");
        if(value==null || !value.matches("[1-9][0-9]{0,18}")) throw new BridgeException("OWNER_REQUIRED",400);
        try { return Long.parseLong(value); } catch(NumberFormatException invalid) { throw new BridgeException("OWNER_REQUIRED",400); }
    }
}
