package com.hmdp.support.knowledge;

import com.hmdp.support.auth.SupportAuthentication;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/knowledge-gaps")
public class KnowledgeGapController {
    private final KnowledgeGapService service;
    public KnowledgeGapController(KnowledgeGapService service) { this.service=service; }
    public record Version(long expectedVersion) {}
    @GetMapping Object list(@RequestParam String shopId,HttpServletRequest request) { return service.list(SupportAuthentication.actor(request),shopId); }
    @PostMapping("/{id}/link") Object link(@PathVariable String id,@RequestBody KnowledgeGapService.Link body,HttpServletRequest request) { return service.link(SupportAuthentication.actor(request),id,body); }
    @PostMapping("/{id}/verify") Object verify(@PathVariable String id,@RequestBody Version body,HttpServletRequest request) { return service.verify(SupportAuthentication.actor(request),id,body.expectedVersion()); }
}
