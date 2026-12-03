package com.hmdp.support.knowledge;

import com.hmdp.support.agent.AgentPlan;
import com.hmdp.support.auth.*;
import com.hmdp.support.business.BusinessGateway;
import com.hmdp.support.common.SupportException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/api/knowledge")
public class KnowledgeController {
    private final KnowledgeService service;
    private final KnowledgeRepository repository;
    private final PolicyDeliveryService delivery;
    private final BusinessGateway business;
    public KnowledgeController(KnowledgeService service,KnowledgeRepository repository,PolicyDeliveryService delivery,BusinessGateway business) { this.service=service; this.repository=repository; this.delivery=delivery; this.business=business; }
    public record Version(@Min(0) long expectedVersion) {}
    public record Publish(@Min(0) long expectedVersion,String supersedesId) {}
    public record Withdraw(@Min(0) long expectedVersion,@NotBlank @Size(max=1000) String reason) {}
    @GetMapping Object list(@RequestParam String shopId,HttpServletRequest request) {
        var actor=SupportAuthentication.actor(request); actor.requireScope(shopId);
        return repository.listScope(shopId).stream().map(doc->Map.of("document",doc,"delivery",doc.voucherId()==null?Map.of():delivery.status(doc.voucherId()))).toList();
    }
    @PostMapping Object draft(@RequestBody KnowledgeService.Draft body,HttpServletRequest request) {
        var actor=SupportAuthentication.actor(request); actor.requireEditor(body.shopId());
        if(body.voucherId()!=null) {
            var voucher=business.read(actor.userId(),AgentPlan.ReadTool.GET_VOUCHER,body.voucherId()).items();
            if(voucher.size()!=1 || !Objects.equals(voucher.getFirst().get("shopId"),body.shopId())) throw SupportException.forbidden();
        }
        return service.createDraft(actor,body);
    }
    @PostMapping("/{id}/submit") Object submit(@PathVariable String id,@Valid @RequestBody Version body,HttpServletRequest request) { return service.submit(SupportAuthentication.actor(request),id,body.expectedVersion()); }
    @PostMapping("/{id}/publish") Object publish(@PathVariable String id,@Valid @RequestBody Publish body,HttpServletRequest request) { return service.publish(SupportAuthentication.actor(request),id,body.expectedVersion(),body.supersedesId()); }
    @PostMapping("/{id}/withdraw") Object withdraw(@PathVariable String id,@Valid @RequestBody Withdraw body,HttpServletRequest request) { return service.withdraw(SupportAuthentication.actor(request),id,body.expectedVersion(),body.reason()); }
}
