package com.hmdp.config;

import com.hmdp.utils.LoginIntercepter;
import com.hmdp.utils.RefreshTokenIntercepter;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import javax.annotation.Resource;

@Configuration
public class WebMvcIntercepter implements WebMvcConfigurer {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private com.hmdp.support.SupportBridgeAuthentication supportBridgeAuthentication;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(supportBridgeAuthentication).addPathPatterns("/internal/support/**").order(-1);
        registry.addInterceptor(new LoginIntercepter())
                .excludePathPatterns(
                        "/internal/support/**",
                        "/user/code",
                        "/user/login",
                        "/shop-type/**",
                        "/voucher/seckill",
                        "/voucher/list/**",
                        "/shop/**"
                ).order(1);
        registry.addInterceptor(new RefreshTokenIntercepter(stringRedisTemplate)).addPathPatterns("/**").order(0);
    }
}
