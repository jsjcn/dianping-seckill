package com.hmdp.utils;

import cn.hutool.core.lang.UUID;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import javax.annotation.Resource;
import java.util.Collection;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

public class SimpleRedisLock implements Ilock{

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    public SimpleRedisLock(String name, StringRedisTemplate stringRedisTemplate) {
        this.name = name;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    private String name;
    public static final String KEY_Pre = "lock:";
    public static final String ID_Pre = UUID.randomUUID().toString(true);
    private static final DefaultRedisScript<Long> RedisScript;
    static {
        RedisScript = new DefaultRedisScript<>();
        RedisScript.setLocation(new ClassPathResource("unlock.lua"));
        RedisScript.setResultType(Long.class);
    }

    @Override
    public Boolean tryLock(long timesec) {

        String UUid = ID_Pre + Thread.currentThread().getId();

        Boolean success = stringRedisTemplate.opsForValue().setIfAbsent(KEY_Pre + name, UUid, timesec, TimeUnit.SECONDS);
        return success;
    }



    @Override
    public void unlock() {
        stringRedisTemplate.execute(RedisScript,
                Collections.singletonList(KEY_Pre + name),
                ID_Pre + Thread.currentThread().getId());
    }
//    @Override
//    public void unlock() {
//
//        String UUid = ID_Pre + Thread.currentThread().getId();
//        String s = stringRedisTemplate.opsForValue().get(KEY_Pre + name);
//
//        if (s.equals(UUid)){
//            stringRedisTemplate.delete(KEY_Pre + name);
//        }
//
//    }
}
