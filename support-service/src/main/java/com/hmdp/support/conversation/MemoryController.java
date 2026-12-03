package com.hmdp.support.conversation;

import com.hmdp.support.auth.SupportAuthentication;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;

@RestController
@RequestMapping("/api/memories")
public class MemoryController {
    private final MemoryService memory;
    public MemoryController(MemoryService memory) { this.memory=memory; }
    public record Preference(@NotNull MemoryService.Key key,@NotBlank @Size(max=200) String value,boolean explicitConsent,
                             @NotNull Instant expiresAt,String sourceMessageId,@Min(0) long expectedVersion) {}
    @GetMapping Object list(HttpServletRequest request) { return memory.get(SupportAuthentication.actor(request)); }
    @PutMapping Object put(@Valid @RequestBody Preference body,HttpServletRequest request) {
        return memory.put(SupportAuthentication.actor(request),body.key(),body.value(),body.explicitConsent(),body.expiresAt(),body.sourceMessageId(),body.expectedVersion());
    }
    @DeleteMapping("/{id}") Object delete(@PathVariable String id,@RequestParam long expectedVersion,HttpServletRequest request) {
        return memory.delete(SupportAuthentication.actor(request),id,expectedVersion);
    }
}
