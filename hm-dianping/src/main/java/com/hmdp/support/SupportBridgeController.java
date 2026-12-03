package com.hmdp.support;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import javax.servlet.http.HttpServletRequest;
import java.util.Map;

@RestController
@RequestMapping("/internal/support")
@ConditionalOnProperty(name="support.bridge-enabled",havingValue="true")
public class SupportBridgeController {
    private final SupportBridgeService service;
    private final PurchasePolicySnapshots policies;
    public SupportBridgeController(SupportBridgeService service,PurchasePolicySnapshots policies) { this.service=service; this.policies=policies; }
    public static class Binding {
        public long shopId;
        public long sequence;
        public String documentId;
        public Integer version;
        public String checksum;
    }
    @PutMapping("/vouchers/{id}/policy-binding") public Object bind(@PathVariable long id,@RequestBody Binding body) {
        return policies.bindForShop(body.shopId,id,body.sequence,body.documentId,body.version,body.checksum);
    }
    @GetMapping("/shops/{id}") public Object shop(@PathVariable long id) { return service.shop(id); }
    @GetMapping("/shops") public Object shops() { return service.shops(); }
    @GetMapping("/vouchers/{id}") public Object voucher(@PathVariable long id) { return service.voucher(id); }
    @GetMapping("/shops/{id}/vouchers") public Object vouchers(@PathVariable long id) { return service.vouchers(id); }
    @GetMapping("/orders/{id}") public Object order(@PathVariable long id,HttpServletRequest request) { return service.order(SupportBridgeAuthentication.owner(request),id); }
    @GetMapping("/orders") public Object orders(HttpServletRequest request) { return service.myOrders(SupportBridgeAuthentication.owner(request)); }
    @GetMapping("/operations/{id}") public Object operation(@PathVariable String id,HttpServletRequest request) { return service.operation(SupportBridgeAuthentication.owner(request),id); }
    @PostMapping("/operations/{id}/cancel") public Object cancel(@PathVariable String id,@RequestBody Map<String,String> body,HttpServletRequest request) {
        if(body.size()!=2 || !body.containsKey("orderId") || !body.containsKey("parameterHash")) throw new BridgeException("INVALID_OPERATION",400);
        long order; try { order=Long.parseLong(body.get("orderId")); if(order<=0) throw new NumberFormatException(); } catch(RuntimeException invalid) { throw new BridgeException("INVALID_ORDER_ID",400); }
        return service.cancel(SupportBridgeAuthentication.owner(request),id,order,body.get("parameterHash"));
    }
}
