package com.jiuwen.credit.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import io.opentelemetry.api.trace.Span;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Langfuse 展示字段 rail：在 OtelRail 创建的 span 上补充 langfuse.* 属性
 * （observation type/input/output、session id、trace name、模型参数等）。
 *
 * <p>与示例 22_java_langfuse 的差异：sessionId 不在构建期固定，而是每次回调从
 * {@code ctx.getSession().getSessionId()} 动态获取（本项目中即审批单号 approvalNo），
 * 支持并发请求各自聚合到 Langfuse 的独立 session。</p>
 *
 * <p>保持默认 priority（50）：OtelRail 为 0，label rail 的 after 回调先执行，
 * 此时 span 仍为 current 且未 end，setAttribute 生效。</p>
 */
@Slf4j
public class LangfuseLabelRail extends AgentRail {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final String traceName;
    private final String subAgentName;
    private final String modelParametersJson;

    public LangfuseLabelRail(String traceName, String subAgentName, Object modelRequestConfig) {
        this.traceName = traceName;
        this.subAgentName = subAgentName;
        this.modelParametersJson = toJson(modelRequestConfig);
    }

    @Override
    public void afterInvoke(AgentCallbackContext ctx) {
        if (ctx.getInputs() instanceof InvokeInputs input) {
            labelCurrentSpan(sessionIdOf(ctx), "agent",
                    Map.of("query", input.getQuery()), input.getResult());
            log.info("OTEL_TRACE_ID={} sub_agent={}",
                    Span.current().getSpanContext().getTraceId(), subAgentName);
        }
    }

    @Override
    public void afterModelCall(AgentCallbackContext ctx) {
        if (ctx.getException() == null && ctx.getInputs() instanceof ModelCallInputs input) {
            labelCurrentSpan(sessionIdOf(ctx), "generation",
                    input.getMessages(), input.getResponse());
            if (modelParametersJson != null) {
                Span.current().setAttribute("langfuse.observation.model.parameters", modelParametersJson);
            }
        }
    }

    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        if (ctx.getException() == null && ctx.getInputs() instanceof ToolCallInputs input) {
            labelCurrentSpan(sessionIdOf(ctx), "tool",
                    input.getToolArgs(), input.getToolResult());
        }
    }

    /** 每请求动态获取 session id（本项目为审批单号）。 */
    private static String sessionIdOf(AgentCallbackContext ctx) {
        if (ctx.getSession() != null && ctx.getSession().getSessionId() != null) {
            return ctx.getSession().getSessionId();
        }
        return "";
    }

    /** 写 Langfuse 展示字段到当前 span（包可见，便于单测）。 */
    void labelCurrentSpan(String sessionId, String type, Object input, Object output) {
        Span span = Span.current();
        span.setAttribute("langfuse.observation.type", type);
        span.setAttribute("langfuse.observation.input", toJson(input));
        span.setAttribute("langfuse.observation.output", toJson(output));
        span.setAttribute("langfuse.session.id", sessionId);
        span.setAttribute("langfuse.trace.name", traceName);
        span.setAttribute("langfuse.trace.metadata.sub_agent", subAgentName);
        span.setAttribute("langfuse.version", "jiuwen-java-guangfa");
        span.setAttribute("langfuse.environment", "dev");
    }

    private static String toJson(Object value) {
        if (value == null) {
            return "";
        }
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception | StackOverflowError e) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("serialization_error", e.getMessage());
            try {
                return JSON.writeValueAsString(fallback);
            } catch (Exception ignored) {
                return "{}";
            }
        }
    }
}
