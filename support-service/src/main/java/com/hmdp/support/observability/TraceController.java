package com.hmdp.support.observability;

import com.hmdp.support.auth.SupportAuthentication;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/observability")
public class TraceController {
    private final ExecutionTrace traces;
    public TraceController(ExecutionTrace traces) { this.traces=traces; }
    @GetMapping("/traces") Object traces(@RequestParam String conversationId,@RequestParam(defaultValue="100") int limit,HttpServletRequest request) {
        return traces.list(SupportAuthentication.actor(request),conversationId,limit);
    }
    @GetMapping("/metrics") Object metrics(HttpServletRequest request) { return traces.metrics(SupportAuthentication.actor(request)); }
}
