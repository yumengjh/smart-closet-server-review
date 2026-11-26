package com.smartcloset.agent;

import com.smartcloset.image.ProcessingException;
import java.io.IOException;
import java.util.LinkedHashMap;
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
        Map.entry("PROVIDER_UNAVAILABLE","模型服务暂时不可用，请稍后再试。"),
        Map.entry("NETWORK_ERROR","模型或工具连接失败。"),
        Map.entry("RUNTIME_ERROR","模型或工具请求未完成。"));
    /** What the user is told (Issue #120): one actionable sentence per class and a hint the page turns into a button or advice. */
    private static final Map<String,String[]> ADVICE=Map.ofEntries(
        Map.entry("INPUT_LIMIT",new String[]{"这段对话太长了，请新开一个对话再试。","NEW_SESSION"}),
        Map.entry("MODEL_LIMIT",new String[]{"这件事步骤太多，没能在限定次数内完成，请拆成更小的请求再试。","RETRY"}),
        Map.entry("EMPTY_MODEL_OUTPUT",new String[]{"模型这次没有给出回复，请重试一次或换种说法；本次不计次。","RETRY"}),
        Map.entry("SCHEMA_ERROR",new String[]{"助手这次生成的操作参数有误，没有执行，请换种说法再试一次。","RETRY"}),
        Map.entry("TIMEOUT",new String[]{"模型响应超时，请稍后再试；本次不计次。","LATER"}),
        Map.entry("PROVIDER_ERROR",new String[]{"模型服务暂时繁忙或不可用，请稍后再试；本次不计次。","LATER"}),
        Map.entry("PROVIDER_UNAVAILABLE",new String[]{"模型服务暂时繁忙或不可用，请稍后再试；本次不计次。","LATER"}),
        Map.entry("NETWORK_ERROR",new String[]{"与模型服务的连接中断，请稍后再试；本次不计次。","LATER"}),
        Map.entry("GLOBAL_MODEL_BUDGET_EXCEEDED",new String[]{"全站今日模型调用额度已用完，请明天再试。","NONE"}),
        Map.entry("PERMIT_FAILED",new String[]{"模型资源暂时繁忙，请稍后再试；本次不计次。","LATER"}));
    static final String FALLBACK="助手回复中断，请查看已返回内容后主动重试。";
    /** @param retry RETRY (send again), LATER (wait), NEW_SESSION (open a new conversation) or NONE */
    record View(String code,String errorType,String message,String retry) {
        Map<String,Object> frame(){var out=new LinkedHashMap<String,Object>();out.put("message",message);out.put("code",code);out.put("errorType",errorType);out.put("retry",retry);return out;}
    }
    static View view(Exception e,boolean deadlineHit) {
        if(e instanceof AgentRuntimeFailure failure) {
            var advice=ADVICE.get(failure.errorType);
            return new View(failure.errorType.equals("GLOBAL_MODEL_BUDGET_EXCEEDED")?"GLOBAL_MODEL_BUDGET_EXCEEDED":"AGENT_RUN_FAILED",failure.errorType,advice==null?FALLBACK:advice[0],advice==null?"RETRY":advice[1]);
        }
        if(e instanceof ProcessingException rejected)return new View(rejected.code(),"REQUEST_REJECTED",rejected.getMessage(),"RETRY");
        if(deadlineHit)return new View("AGENT_RUN_FAILED","TIMEOUT",ADVICE.get("TIMEOUT")[0],"LATER");
        if(e instanceof IOException io&&"output-too-large".equals(io.getMessage()))return new View("AGENT_RUN_FAILED","OUTPUT_TOO_LARGE","回复过长，已中断，请把问题说得更具体一些。","RETRY");
        return new View("AGENT_RUN_FAILED",e.getClass().getSimpleName().equals("IOException")?"STREAM_INTERRUPTED":"RUNTIME_ERROR",FALLBACK,"RETRY");
    }
    final String errorType;
    private AgentRuntimeFailure(String type) { super(MESSAGES.get(type));errorType=type; }
    static AgentRuntimeFailure of(String type) { return new AgentRuntimeFailure(MESSAGES.containsKey(type)?type:"RUNTIME_ERROR"); }
    static AgentRuntimeFailure from(JsonNode data) {
        String type=data.path("errorType").asText("RUNTIME_ERROR");
        return new AgentRuntimeFailure(MESSAGES.containsKey(type)?type:"RUNTIME_ERROR");
    }
}
