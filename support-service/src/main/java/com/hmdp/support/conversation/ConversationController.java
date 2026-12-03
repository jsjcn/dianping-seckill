package com.hmdp.support.conversation;

import com.hmdp.support.auth.SupportAuthentication;
import com.hmdp.support.common.Json;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class ConversationController {
    private final ConversationStore store;
    private final Json json;
    public ConversationController(ConversationStore store,Json json) { this.store=store; this.json=json; }
    public record MessageRequest(@NotBlank @Size(max=80) String messageId,@NotBlank @Size(max=4000) String content,@Min(0) long expectedVersion) {}
    @GetMapping("/session") Object session(HttpServletRequest request) { return SupportAuthentication.actor(request); }
    @GetMapping("/conversations") Object list(HttpServletRequest request) { return store.list(SupportAuthentication.actor(request)); }
    @PostMapping("/conversations") Object create(HttpServletRequest request) { return store.create(SupportAuthentication.actor(request)); }
    @GetMapping("/conversations/{id}") Object get(@PathVariable String id,HttpServletRequest request) {
        var actor=SupportAuthentication.actor(request); return Map.of("conversation",store.get(actor,id),"messages",store.timeline(actor,id));
    }
    @PostMapping("/conversations/{id}/messages") ResponseEntity<?> message(@PathVariable String id,@Valid @RequestBody MessageRequest body,HttpServletRequest request) {
        return ResponseEntity.accepted().body(store.accept(SupportAuthentication.actor(request),id,body.expectedVersion(),body.messageId(),body.content()));
    }
    @GetMapping("/conversations/{id}/turns/{messageId}") Object turn(@PathVariable String id,@PathVariable String messageId,HttpServletRequest request) {
        var turn=store.turn(SupportAuthentication.actor(request),id,messageId);
        return Map.of("messageId",turn.messageId(),"version",turn.version(),"state",turn.state(),
            "response",turn.responseJson()==null ? Map.of() : json.tree(turn.responseJson()));
    }
}
