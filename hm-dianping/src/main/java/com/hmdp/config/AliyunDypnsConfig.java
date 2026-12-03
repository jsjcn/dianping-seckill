package com.hmdp.config;

import com.aliyun.dypnsapi20170525.Client;
import com.aliyun.teaopenapi.models.Config;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class AliyunDypnsConfig {

    @Value("${aliyun.dypns.access-key-id}")
    private String accessKeyId;

    @Value("${aliyun.dypns.access-key-secret}")
    private String accessKeySecret;

    @Value("${aliyun.dypns.region-id}")
    private String regionId;

    @Bean
    public Client dypnsClient() throws Exception {
        Config config = new Config()
                .setAccessKeyId(accessKeyId)
                .setAccessKeySecret(accessKeySecret)
                .setRegionId(regionId)
                .setEndpoint("dypnsapi.aliyuncs.com");

        return new Client(config);
    }
}