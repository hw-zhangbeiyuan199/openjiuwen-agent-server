package com.jiuwen.credit.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiuwen.credit.config.AppProperties;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.session.SessionContextHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * get_data_by_topics 信贷取数工具（对齐 Python 版）。
 *
 * <p>审批单号通过执行上下文的 session 携带（sessionId = approvalNo，
 * 由 SubAgentComponent 创建 AgentSession 时注入），替代 Python 版的 contextvars
 * ——规避跨 Pregel 节点/线程不传递的问题，且天然支持并发请求隔离。</p>
 */
@Slf4j
@Component
public class CreditDataTool {

    private final DataMapper dataMapper;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private volatile LocalFunction tool;

    public CreditDataTool(AppProperties appProperties) {
        this.dataMapper = new DataMapper(appProperties.dataPath(), appProperties.getDataFile());
    }

    /** 获取（惰性构建）工具实例；同一实例可注册给多个 agent。 */
    public LocalFunction get() {
        LocalFunction result = this.tool;
        if (result == null) {
            synchronized (this) {
                if (this.tool == null) {
                    this.tool = build();
                }
                result = this.tool;
            }
        }
        return result;
    }

    private LocalFunction build() {
        ToolCard card = ToolCard.builder()
                .id("get_data_by_topics")
                .name("get_data_by_topics")
                .description("按数据主题获取信贷数据，可用主题如：信用信息、影像资料提取信息、工商信息、"
                        + "担保信息、贷款业务信息、风险引擎信息、司法信息、行内信息、行外信息、"
                        + "基础信息、贷款当事人信息、经营企业信息")
                .inputParams(Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "data_requirements", Map.of(
                                        "type", "array",
                                        "items", Map.of("type", "string"),
                                        "description", "数据主题列表，如 [\"信用信息\", \"影像资料提取信息\"]")),
                        "required", List.of("data_requirements")))
                .build();
        return new LocalFunction(card, (inputs, kwargs) -> {
            List<String> topics = resolveTopics(inputs);
            String approvalNo = resolveApprovalNo(kwargs);
            Map<String, Object> data = dataMapper.getMappedData(approvalNo, topics);
           
            return toJson(data);
        });
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return "{\"error\":\"数据序列化失败: " + e.getMessage() + "\"}";
        }
    }

    /**
     * 解析取数主题参数：优先 data_requirements（工具 schema 参数名），
     * 缺失或为空时回退读 topics——兼容历史 skill 文档使用 topics 参数名的传参，
     * 避免 LLM 按旧文档调用时得到空结果。
     */
    static List<String> resolveTopics(Map<String, Object> inputs) {
        if (inputs == null) {
            return new ArrayList<>();
        }
        Object raw = inputs.get("data_requirements");
        if (isEmptyArg(raw)) {
            raw = inputs.get("topics");
        }
        return toStringList(raw);
    }

    private static boolean isEmptyArg(Object value) {
        if (value == null) {
            return true;
        }
        if (value instanceof List<?> list) {
            return list.isEmpty();
        }
        return value instanceof String s && s.isBlank();
    }

    private static List<String> toStringList(Object value) {
        List<String> result = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    result.add(String.valueOf(item));
                }
            }
        } else if (value instanceof String s && !s.isBlank()) {
            result.add(s);
        }
        return result;
    }

    /**
     * 从工具执行 kwargs 的 session 中解析 approvalNo（sessionId）；失败时回退
     * SessionContextHolder（LocalFunction 执行期间框架会绑定当前 session）。
     */
    private static String resolveApprovalNo(Map<String, Object> kwargs) {
        String sessionId = sessionIdOf(kwargs == null ? null : kwargs.get("session"));
        if (sessionId == null || sessionId.isBlank()) {
            sessionId = sessionIdOf(SessionContextHolder.getCurrentSession());
        }
        return sessionId;
    }

    private static String sessionIdOf(Object session) {
        if (session instanceof AgentSessionApi api) {
            return api.getSessionId();
        }
        if (session instanceof BaseSession baseSession) {
            return baseSession.getSessionId();
        }
        if (session != null) {
            try {
                Object id = session.getClass().getMethod("getSessionId").invoke(session);
                if (id instanceof String s) {
                    return s;
                }
            } catch (ReflectiveOperationException ignored) {
                // 未知 session 类型，放弃
            }
        }
        return null;
    }
}
