package com.hmdp.support.business;

import com.hmdp.support.auth.SupportAuthentication;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/operations")
public class OperationController {
    private final OperationService operations;
    public OperationController(OperationService operations) { this.operations=operations; }
    public record Confirmation(@NotBlank @Size(max=200) String confirmationToken,@Min(1) long expectedVersion) {}
    @GetMapping("/{id}") Object get(@PathVariable String id,HttpServletRequest request) { return operations.get(SupportAuthentication.actor(request),id); }
    @PostMapping("/{id}/confirm") Object confirm(@PathVariable String id,@Valid @RequestBody Confirmation body,HttpServletRequest request) {
        return operations.confirm(SupportAuthentication.actor(request),id,body.confirmationToken(),body.expectedVersion());
    }
}
