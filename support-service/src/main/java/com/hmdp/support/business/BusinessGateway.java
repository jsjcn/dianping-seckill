package com.hmdp.support.business;

import com.hmdp.support.agent.AgentPlan;
import java.util.*;

public interface BusinessGateway {
    record ReadResult(AgentPlan.ReadTool tool,List<Map<String,Object>> items) { public ReadResult { items=List.copyOf(items); } }
    ReadResult read(String owner,AgentPlan.ReadTool tool,String id);
    Map<String,Object> cancel(String owner,String operationId,String orderId,String parameterHash);
    Optional<Map<String,Object>> operation(String owner,String operationId);
    void bindPolicy(String shopId,String voucherId,long sequence,String documentId,Integer version,String checksum);
    List<Map<String,Object>> shops(String owner);
}
