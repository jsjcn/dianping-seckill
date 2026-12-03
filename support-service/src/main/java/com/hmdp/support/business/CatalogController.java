package com.hmdp.support.business;

import com.hmdp.support.agent.AgentPlan;
import com.hmdp.support.auth.SupportAuthentication;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/catalog")
public class CatalogController {
    private final BusinessGateway business;
    public CatalogController(BusinessGateway business) { this.business=business; }
    @GetMapping("/shops") Object shops(HttpServletRequest request) { return business.shops(SupportAuthentication.actor(request).userId()); }
    @GetMapping("/shops/{id}/vouchers") Object vouchers(@PathVariable String id,HttpServletRequest request) { return business.read(SupportAuthentication.actor(request).userId(),AgentPlan.ReadTool.LIST_VOUCHERS,id).items(); }
}
