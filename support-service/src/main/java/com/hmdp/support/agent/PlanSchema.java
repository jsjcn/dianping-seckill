package com.hmdp.support.agent;

import java.util.*;

public final class PlanSchema {
    private PlanSchema() {}
    private static Map<String,Object> enumeration(Enum<?>[] values) {
        return Map.of("type","string","enum",Arrays.stream(values).map(Enum::name).toList());
    }
    private static Map<String,Object> object(Map<String,Object> properties) {
        return Map.of("type","object","properties",properties,"required",List.copyOf(properties.keySet()),"additionalProperties",false);
    }
    public static Map<String,Object> function() {
        var string=Map.<String,Object>of("type","string");
        var slotName=Map.<String,Object>of("type","string","enum",AgentPlanner.SLOT_NAMES.stream().sorted().toList());
        var slotValue=Map.<String,Object>of("type","string","description","必须是字符串。日期YYYY-MM-DD、时间HH:mm、布尔值true/false；保留用户明确提供的实体编号。预约字段为reservationConfirmed，堂食字段为dineIn。");
        Map<String,Object> properties=new LinkedHashMap<>();
        properties.put("action",enumeration(AgentPlan.Action.values()));
        properties.put("intent",enumeration(AgentPlan.Intent.values()));
        properties.put("newTask",Map.of("type","boolean"));
        properties.put("resumeTaskId",string);
        properties.put("slotUpdates",Map.of("type","array","items",object(Map.of("name",slotName,"value",slotValue,"sourceQuote",string))));
        properties.put("missingSlots",Map.of("type","array","items",slotName));
        properties.put("query",string);
        properties.put("readTool",enumeration(AgentPlan.ReadTool.values()));
        properties.put("quotes",Map.of("type","array","items",object(Map.of("documentId",string,"quote",string))));
        properties.put("handoffReason",string);
        return Map.of("name","propose_step","description","提出客服下一步动作，由服务器核实权限、参数与证据后执行。",
                      "parameters",object(properties));
    }
}
