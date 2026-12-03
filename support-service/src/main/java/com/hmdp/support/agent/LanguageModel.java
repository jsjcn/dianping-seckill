package com.hmdp.support.agent;

import java.util.List;
import java.util.Map;

public interface LanguageModel {
    record Reply(String toolName, String arguments, String model, int inputTokens, int outputTokens) {}
    Reply propose(List<Map<String,Object>> messages, Map<String,Object> functionSchema, java.time.Duration timeout);
}
