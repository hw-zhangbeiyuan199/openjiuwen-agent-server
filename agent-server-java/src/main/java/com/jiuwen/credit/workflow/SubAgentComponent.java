package com.jiuwen.credit.workflow;

import com.jiuwen.credit.core.AgentResults;
import com.jiuwen.credit.core.AgentSessions;
import com.jiuwen.credit.core.JsonExtractor;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.workflow.WorkflowComponent;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 子智能体节点：按 task 关键词路由，命中则运行 ReActAgent 执行其 skills
 * （对齐 Python 版 SubAgentComponent）。
 *
 * <ul>
 *   <li>不命中关键词：返回 skipped，不调 LLM（零 token）</li>
 *   <li>命中：经 {@link AgentSessions#create} 创建会话并 invoke agent
 *       （sessionId=approvalNo 供 get_data_by_topics 取数，agent_hint.session_id 为
 *       每次会话唯一 UUID；AgentHint 开启时会话携带 KVCacheRuntime 并在结束统一释放），
 *       结果（JSON 解析后）写入 shared[key]（替代 Python 版 contextvars）</li>
 * </ul>
 */
@Slf4j
public class SubAgentComponent extends WorkflowComponent<Object, Object> {

    private final ReActAgent agent;
    private final String name;
    private final List<String> keywords;
    private final List<String> skillNames;
    private final Map<String, Object> shared;
    private final String key;

    public SubAgentComponent(ReActAgent agent, String name, List<String> keywords,
                             List<String> skillNames, Map<String, Object> shared, String key) {
        this.agent = agent;
        this.name = name;
        this.keywords = keywords == null ? List.of() : keywords;
        this.skillNames = skillNames == null ? List.of() : skillNames;
        this.shared = shared;
        this.key = key;
    }

    /** task 为空视为全量；否则任一关键词命中即执行。 */
    public boolean taskMatches(String task) {
        if (task == null || task.isBlank()) {
            return true;
        }
        if (keywords.isEmpty()) {
            return true;
        }
        return keywords.stream().anyMatch(task::contains);
    }

    @Override
    public Object invoke(Object inputs, BaseSession session, ModelContext context) {
        Map<String, Object> inputMap = DataPrefetchComponent.asMap(inputs);
        String approvalNo = DataPrefetchComponent.str(inputMap.get("approvalNo"));
        String task = DataPrefetchComponent.str(inputMap.get("task"));

        if (!taskMatches(task)) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("sub_agent", name);
            meta.put("status", "skipped");
            meta.put("reason", "task=" + task + " 未命中关键词 " + keywords);
            List<Map<String, Object>> skills = new ArrayList<>();
            for (String sn : skillNames) {
                skills.add(Map.of("skill_name", sn, "status", "skipped"));
            }
            meta.put("skills", skills);
            shared.put(key, meta);
            return meta;
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        try {
            String query = buildQuery(approvalNo, task);
            Object result;
            // AgentHint 开启时会话携带 KVCacheRuntime，结束统一释放（幂等）
            try (AgentSessions.KvSession kvSession = AgentSessions.create(approvalNo, agent)) {
                Map<String, Object> agentInputs = new LinkedHashMap<>();
                agentInputs.put("query", query);
                agentInputs.put("conversation_id", approvalNo);
                result = agent.invoke(agentInputs, kvSession.session());
            }

            String output = AgentResults.extractOutput(result);
            String finishReason = AgentResults.extractString(result, "finish_reason");
            Object parsed = JsonExtractor.extractJsonNode(output);

            meta.put("sub_agent", name);
            meta.put("status", "completed");
            List<Map<String, Object>> skills = new ArrayList<>();
            for (String sn : skillNames) {
                skills.add(Map.of("skill_name", sn, "status", "executed"));
            }
            meta.put("skills", skills);
            if (AgentResults.isTruncated(finishReason)) {
                meta.put("warning", "LLM 输出被 max_tokens 截断（finish_reason=" + finishReason
                        + "），汇总 JSON 可能不完整，请调大 llm.max-tokens");
                log.warn("子智能体 {} 输出被截断（finish_reason={}，approvalNo={}），JSON 解析可能降级为原始文本",
                        name, finishReason, approvalNo);
            }
            meta.put("result", parsed != null ? parsed : output);
            if (parsed instanceof Map<?, ?> parsedMap) {
                meta.put("summary", parsedMap.get("summary"));
            }
        } catch (Exception e) {
            log.error("子智能体 {} 执行异常（approvalNo={}）", name, approvalNo, e);
            meta.put("sub_agent", name);
            meta.put("status", "error");
            meta.put("reason", e.getMessage() == null ? String.valueOf(e) : e.getMessage());
            meta.put("skills", List.of());
        }
        shared.put(key, meta);
        return meta;
    }

    /**
     * query 中显式限定本 agent 实际注册的 skill 清单（system-prompt 列出的清单可能包含
     * 未注册项，task 也可能跨领域——不限定会导致 LLM 越界分析其他领域 skill，输出膨胀）。
     */
    String buildQuery(String approvalNo, String task) {
        String skillList = String.join("、", skillNames);
        return "审批单号：" + approvalNo + "。调查任务：" + (task.isBlank() ? "全量调查" : task)
                + "。你只负责执行以下 skill：" + skillList + "（不要分析其他领域的 skill）。"
                + "按顺序执行以上 skill，每个 skill 用 get_data_by_topics 获取所需数据，分析保持简洁；"
                + "最后只输出 JSON 汇总（不要输出分析过程或多余解释）：{\"sub_agent\":\"" + name + "\","
                + "\"skills\":[{\"skill_name\":...,\"result\":...}],\"summary\":...}。";
    }
}
