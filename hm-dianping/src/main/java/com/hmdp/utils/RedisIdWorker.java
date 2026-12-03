package com.hmdp.utils;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

@Component
public class RedisIdWorker {


    private static final long BEGIN_TIMESTAMP = 1767225600L;
    private static final long COUNT_BITS = 32;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    
    public long nextId(String keyPrefix){
        LocalDateTime now = LocalDateTime.now();
        long epochSecond = now.toEpochSecond(ZoneOffset.UTC);
        long l = epochSecond - BEGIN_TIMESTAMP;

        String data = now.format(DateTimeFormatter.ofPattern("yyyyMMdd"));

        Long count = stringRedisTemplate.opsForValue().increment("icr" + keyPrefix + ":" + data);

        return l<<COUNT_BITS | count;

    }
}
