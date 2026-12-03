package com.hmdp.support.auth;

import com.hmdp.support.common.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;

/** Same-origin adapter to the existing login API; it never creates its own user identity. */
@RestController
@RequestMapping("/auth")
public class LoginController {
    private final URI base;
    private final Json json;
    private final HttpClient client=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    public LoginController(@Value("${support.business-url}") String base,Json json) { this.base=URI.create(base); this.json=json; }
    public record Phone(@NotBlank @Pattern(regexp="1[3-9][0-9]{9}") String phone) {}
    public record Login(@NotBlank @Pattern(regexp="1[3-9][0-9]{9}") String phone,@NotBlank @Pattern(regexp="[0-9]{6}") String code) {}
    @PostMapping("/code") Object code(@Valid @RequestBody Phone body) { return forward("/user/code?phone="+body.phone(),"",null); }
    @PostMapping("/login") Object login(@Valid @RequestBody Login body) { return forward("/user/login",json.write(body),null); }
    @PostMapping("/logout") Object logout(@RequestHeader("Authorization") String token) {
        if(!token.matches("login:token:[a-fA-F0-9-]{36}")) throw new SupportException("LOGIN_REQUIRED","登录状态无效",401);
        return forward("/user/logout","",token);
    }
    private Object forward(String path,String body,String token) {
        var builder=HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(8)).header("Content-Type","application/json");
        if(token!=null) builder.header("authorization",token);
        try {
            var response=client.send(builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()==401) throw new SupportException("LOGIN_REQUIRED","登录已失效",401);
            if(response.statusCode()!=200 || response.body().length()>16000) throw SupportException.unavailable("LOGIN_SERVICE_UNAVAILABLE","登录服务暂时不可用");
            var result=json.tree(response.body());
            if(!result.path("success").asBoolean()) throw new SupportException("LOGIN_REJECTED",result.path("errorMsg").asText("登录信息不匹配，请检查验证码"),400);
            return result.path("data").isMissingNode() || result.path("data").isNull()?Map.of("success",true):Map.of("success",true,"data",result.path("data"));
        } catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); throw SupportException.unavailable("LOGIN_INTERRUPTED","登录请求已中断"); }
        catch(IOException unavailable) { throw SupportException.unavailable("LOGIN_SERVICE_UNAVAILABLE","登录服务暂时不可用"); }
    }
}
