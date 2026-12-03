package com.hmdp.support.auth;

import com.hmdp.support.common.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BusinessIdentityTest {
    private HttpServer server;
    private JdbcTemplate jdbc;
    private BusinessIdentity identity;
    private final AtomicInteger requests=new AtomicInteger();
    private String forwarded;
    private String body="{\"success\":true,\"data\":{\"id\":101,\"nickName\":\"demo\"}}";
    private int status=200;
    private final String token="login:token:550e8400-e29b-41d4-a716-446655440000";
    @BeforeEach void setup() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/user/me",exchange->{ requests.incrementAndGet(); forwarded=exchange.getRequestHeaders().getFirst("authorization"); byte[] bytes=body.getBytes(StandardCharsets.UTF_8); exchange.sendResponseHeaders(status,bytes.length); exchange.getResponseBody().write(bytes); exchange.close(); });
        server.start(); jdbc=mock(JdbcTemplate.class); identity=new BusinessIdentity("http://127.0.0.1:"+server.getAddress().getPort(),new Json(JsonMapper.builder().build()),jdbc);
        when(jdbc.queryForList("SELECT role,shop_ids_json FROM support_staff WHERE user_id=? AND enabled=TRUE","101")).thenReturn(List.of());
    }
    @AfterEach void stop() { server.stop(0); }
    @Test void onlyOriginalLoginNamespaceCanReachIdentityService() {
        assertThatThrownBy(()->identity.authenticate("seckill:request:101")).isInstanceOf(SupportException.class).extracting("status").isEqualTo(401);
        assertThat(requests.get()).isZero(); verifyNoInteractions(jdbc);
    }
    @Test void customerIdentityComesFromOriginalAuthenticatedEndpoint() {
        Actor actor=identity.authenticate("Bearer "+token); assertThat(actor.userId()).isEqualTo("101"); assertThat(actor.role()).isEqualTo(Actor.Role.CUSTOMER); assertThat(actor.shopIds()).isEmpty(); assertThat(forwarded).isEqualTo(token);
    }
    @Test void staffRoleAndShopScopesComeFromServerSideRegistry() {
        when(jdbc.queryForList("SELECT role,shop_ids_json FROM support_staff WHERE user_id=? AND enabled=TRUE","101")).thenReturn(List.of(Map.of("role","AGENT","shop_ids_json","[\"1\",\"2\"]")));
        var actor=identity.authenticate(token); assertThat(actor.role()).isEqualTo(Actor.Role.AGENT); assertThat(actor.shopIds()).containsExactlyInAnyOrder("1","2");
    }
    @Test void expiredSessionIsRejectedWithoutUsingStaffRegistry() {
        status=401; assertThatThrownBy(()->identity.authenticate(token)).isInstanceOf(SupportException.class).extracting("status").isEqualTo(401); verifyNoInteractions(jdbc);
    }
    @Test void SuccessfulHttpWithInvalidIdentityDoesNotAuthenticate() {
        body="{\"success\":true,\"data\":{\"id\":0,\"role\":\"ADMIN\"}}";
        assertThatThrownBy(()->identity.authenticate(token)).isInstanceOf(SupportException.class); verifyNoInteractions(jdbc);
    }
}
