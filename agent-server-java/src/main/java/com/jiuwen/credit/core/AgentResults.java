package com.jiuwen.credit.core;

import java.util.Map;

/**
 * ReActAgent invoke 返回值解析工具（SubAgentComponent / SkillExecutorService 共用）。
 *
 * <p>invoke 返回 Map，含 {@code output}（最终文本）、{@code result_type}、
 * {@code finish_reason}（answer 路径）等键。</p>
 */
public final class AgentResults {

    private AgentResults() {
    }

    public static String extractString(Object result, String key) {
        if (result instanceof Map<?, ?> map) {
            Object value = map.get(key);
            return value == null ? "" : String.valueOf(value);
        }
        return "";
    }

    public static String extractOutput(Object result) {
        return extractString(result, "output");
    }

    /** 与框架 ReActAgent 同语义：length / max_tokens 表示输出被截断。 */
    public static boolean isTruncated(String finishReason) {
        if (finishReason == null || finishReason.isBlank()) {
            return false;
        }
        String normalized = finishReason.trim().toLowerCase();
        return "length".equals(normalized) || "max_tokens".equals(normalized);
    }
}
