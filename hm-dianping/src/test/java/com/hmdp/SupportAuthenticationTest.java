package com.hmdp;

import com.hmdp.dto.UserDTO;
import com.hmdp.support.SupportBridgeAuthentication;
import com.hmdp.utils.*;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SupportAuthenticationTest {
    @AfterEach void clean() { UserHolder.removeUser(); }
    @Test void arbitraryRedisHashCannotBecomeLoginIdentity() throws Exception {
        StringRedisTemplate redis=mock(StringRedisTemplate.class); RefreshTokenIntercepter interceptor=new RefreshTokenIntercepter(redis);
        MockHttpServletRequest request=new MockHttpServletRequest(); request.addHeader("authorization","seckill:request:123");
        UserDTO stale=new UserDTO(); stale.setId(999L); UserHolder.saveUser(stale);
        assertTrue(interceptor.preHandle(request,new MockHttpServletResponse(),new Object())); assertNull(UserHolder.getUser()); verifyNoInteractions(redis);
    }
    @Test void identityIsRemovedEvenWhenControllerFails() throws Exception {
        UserDTO stale=new UserDTO(); stale.setId(999L); UserHolder.saveUser(stale);
        new RefreshTokenIntercepter(mock(StringRedisTemplate.class)).afterCompletion(new MockHttpServletRequest(),new MockHttpServletResponse(),new Object(),new IllegalStateException("test"));
        assertNull(UserHolder.getUser());
    }
    @Test void internalBridgeRequiresSeparateConfiguredServiceSecret() throws Exception {
        String token="test-internal-service-token-minimum-32"; SupportBridgeAuthentication auth=new SupportBridgeAuthentication(token);
        MockHttpServletRequest request=new MockHttpServletRequest(); MockHttpServletResponse response=new MockHttpServletResponse();
        assertFalse(auth.preHandle(request,response,new Object())); assertEquals(401,response.getStatus());
        request.addHeader("X-Support-Service-Token",token); assertTrue(auth.preHandle(request,new MockHttpServletResponse(),new Object()));
        assertFalse(new SupportBridgeAuthentication("").preHandle(request,new MockHttpServletResponse(),new Object()));
    }
}
