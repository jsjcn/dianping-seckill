package com.hmdp.support.auth;

import com.hmdp.support.common.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

@Service
public class BusinessIdentity {
    private final HttpClient client=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final URI identityUrl;
    private final Json json;
    private final JdbcTemplate jdbc;
    public BusinessIdentity(@Value("${support.business-url}") String base,Json json,JdbcTemplate jdbc) {
        identityUrl=URI.create(base).resolve("/user/me"); this.json=json; this.jdbc=jdbc;
    }
    public Actor authenticate(String authorization) {
        if(authorization==null) throw unauthorized();
        String token=authorization.startsWith("Bearer ") ? authorization.substring(7) : authorization;
        if(!token.matches("login:token:[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}")) throw unauthorized();
        var request=HttpRequest.newBuilder(identityUrl).timeout(Duration.ofSeconds(5)).header("authorization",token).GET().build();
        try {
            var response=client.send(request,HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()==401 || response.statusCode()==403) throw unauthorized();
            if(response.statusCode()!=200) throw SupportException.unavailable("IDENTITY_UNAVAILABLE","登录验证服务暂时不可用");
            var root=json.tree(response.body()); String userId=root.path("data").path("id").asText();
            if(!root.path("success").asBoolean() || !userId.matches("[1-9][0-9]{0,18}")) throw unauthorized();
            var roles=jdbc.queryForList("SELECT role,shop_ids_json FROM support_staff WHERE user_id=? AND enabled=TRUE",userId);
            if(roles.isEmpty()) return new Actor(userId,Actor.Role.CUSTOMER,Set.of());
            var row=roles.getFirst();
            return new Actor(userId,Actor.Role.valueOf((String)row.get("role")),Set.of(json.read((String)row.get("shop_ids_json"),String[].class)));
        } catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); throw SupportException.unavailable("IDENTITY_INTERRUPTED","登录验证已中断"); }
        catch(IOException unavailable) { throw SupportException.unavailable("IDENTITY_UNAVAILABLE","登录验证服务暂时不可用"); }
    }
    private static SupportException unauthorized() { return new SupportException("LOGIN_REQUIRED","请先登录点评账户",401); }
}
