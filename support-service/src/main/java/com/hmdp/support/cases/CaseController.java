package com.hmdp.support.cases;

import com.hmdp.support.auth.SupportAuthentication;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/cases")
public class CaseController {
    private final CaseService cases;
    public CaseController(CaseService cases) { this.cases=cases; }
    public record Version(@Min(0) long expectedVersion) {}
    public record KnowledgeSuggestion(@Min(0) long expectedVersion,@NotBlank @Size(max=1500) String question) {}
    public record Reply(@Min(0) long expectedVersion,@NotBlank @Size(max=70) String messageId,@NotBlank @Size(max=4000) String text,boolean resolve) {}
    @GetMapping Object list(@RequestParam(defaultValue="false") boolean workbench,HttpServletRequest request) { return cases.list(SupportAuthentication.actor(request),workbench); }
    @GetMapping("/{id}") Object detail(@PathVariable String id,HttpServletRequest request) { return cases.detail(SupportAuthentication.actor(request),id); }
    @PostMapping("/{id}/claim") Object claim(@PathVariable String id,@Valid @RequestBody Version body,HttpServletRequest request) { return cases.claim(SupportAuthentication.actor(request),id,body.expectedVersion()); }
    @PostMapping("/{id}/replies") Object reply(@PathVariable String id,@Valid @RequestBody Reply body,HttpServletRequest request) {
        return cases.reply(SupportAuthentication.actor(request),id,body.expectedVersion(),body.messageId(),body.text(),body.resolve());
    }
    @PostMapping("/{id}/messages") Object customerMessage(@PathVariable String id,@Valid @RequestBody Reply body,HttpServletRequest request) {
        return cases.customerMessage(SupportAuthentication.actor(request),id,body.expectedVersion(),body.messageId(),body.text());
    }
    @PostMapping("/{id}/knowledge-gap") Object knowledgeSuggestion(@PathVariable String id,@Valid @RequestBody KnowledgeSuggestion body,HttpServletRequest request) {
        return cases.suggestKnowledge(SupportAuthentication.actor(request),id,body.expectedVersion(),body.question());
    }
}
