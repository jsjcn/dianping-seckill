package com.hmdp.support.common;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
public class HealthController {
    private final boolean demo;
    public HealthController(@Value("${support.demo:false}") boolean demo) { this.demo=demo; }
    @GetMapping("/api/health") Object health() { return Map.of("status","UP","application","dianping-support","demo",demo); }
}
