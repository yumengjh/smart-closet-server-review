package com.smartcloset.agent;

import java.io.IOException;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** Runtime diagnostics are controlled codes, never SDK request text. */
final class AgentRuntimeFailure extends IOException {
    private static final Map<String,String> MESSAGES=Map.ofEntries(
        Map.entry("INPUT_LIMIT","本轮模型输入已达到上限，请缩小查询范围。"),
        Map.entry("MODEL_LIMIT","本轮模型调用已达到上限。"),
        Map.entry("TRACE_FAILED","决策追踪未能保存。"),
        Map.entry("PERMIT_FAILED","模型资源许可未能确认。"),
        Map.entry("GLOBAL_MODEL_BUDGET_EXCEEDED","全站今日模型调用额度已用完，请明天再试。"),
        Map.entry("EMPTY_MODEL_OUTPUT","模型没有返回回复。"),
        Map.entry("TIMEOUT","模型或工具请求超时或已取消。"),
        Map.entry("SCHEMA_ERROR","工具参数未通过校验。"),
        Map.entry("PROVIDER_ERROR","模型服务请求失败。"),
        Map.entry("NETWORK_ERROR","模型或工具连接失败。"),
        Map.entry("RUNTIME_ERROR","模型或工具请求未完成。"));
    final String errorType;
    private AgentRuntimeFailure(String type) { super(MESSAGES.get(type));errorType=type; }
    static AgentRuntimeFailure of(String type) { return new AgentRuntimeFailure(MESSAGES.containsKey(type)?type:"RUNTIME_ERROR"); }
    static AgentRuntimeFailure from(JsonNode data) {
        String type=data.path("errorType").asText("RUNTIME_ERROR");
        return new AgentRuntimeFailure(MESSAGES.containsKey(type)?type:"RUNTIME_ERROR");
    }
}
