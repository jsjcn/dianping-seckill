package com.hmdp.support.agent;

import java.util.List;

/** A proposal from the model. It never grants permission or directly executes a tool. */
public record AgentPlan(Action action, Intent intent, boolean newTask, String resumeTaskId,
                        List<SlotUpdate> slotUpdates, List<String> missingSlots, String query,
                        ReadTool readTool, List<Quote> quotes, String handoffReason) {
    public enum Action { ASK_USER, RETRIEVE, CALL_READ_TOOL, PROPOSE_ACTION, ANSWER, HANDOFF }
    public enum Intent { COUPON_CONSULTATION, KNOWLEDGE_QUERY, ORDER_QUERY, CANCEL_ORDER, AFTERSALES, GENERAL }
    public enum ReadTool { NONE, GET_VOUCHER, LIST_VOUCHERS, GET_SHOP, GET_ORDER, LIST_MY_ORDERS }
    public record SlotUpdate(String name, String value, String sourceQuote) {}
    public record Quote(String documentId, String quote) {}
}
