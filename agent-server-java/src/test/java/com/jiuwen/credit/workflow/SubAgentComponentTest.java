package com.jiuwen.credit.workflow;

import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/** SubAgentComponent 关键词路由测试（不调 LLM）。 */
class SubAgentComponentTest {

    private SubAgentComponent component(List<String> keywords) {
        // 未 configure 的 agent 仅用于占位；本测试只走“跳过”路径，不会真正调用
        ReActAgent placeholder = new ReActAgent(
                new AgentCard("test-agent", "test-agent", "test"));
        return new SubAgentComponent(placeholder, "测试子智能体",
                keywords, List.of("skill-a"), new ConcurrentHashMap<>(), "test");
    }

    @Test
    void emptyTaskMatchesAll() {
        assertThat(component(List.of("客户")).taskMatches("")).isTrue();
        assertThat(component(List.of("客户")).taskMatches(null)).isTrue();
    }

    @Test
    void noKeywordsMatchesAll() {
        assertThat(component(List.of()).taskMatches("任意任务")).isTrue();
    }

    @Test
    void keywordHit() {
        SubAgentComponent c = component(List.of("客户", "个人", "征信"));
        assertThat(c.taskMatches("客户信息调查")).isTrue();
        assertThat(c.taskMatches("个人流水核验")).isTrue();
        assertThat(c.taskMatches("征信排查")).isTrue();
    }

    @Test
    void keywordMiss() {
        SubAgentComponent c = component(List.of("客户", "个人"));
        assertThat(c.taskMatches("企业工商调查")).isFalse();
        assertThat(c.taskMatches("担保人核查")).isFalse();
    }

    @Test
    void shouldReturnSkippedMetaWithoutInvokingAgent() {
        Map<String, Object> shared = new ConcurrentHashMap<>();
        SubAgentComponent c = new SubAgentComponent(
                null, "测试子智能体", List.of("客户"), List.of("skill-a"), shared, "customer");
        Object meta = c.invoke(Map.of("approvalNo", "AP1", "task", "企业信息调查"),
                (com.openjiuwen.core.session.BaseSession) null, null);
        assertThat(meta).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> metaMap = (Map<String, Object>) meta;
        assertThat(metaMap.get("status")).isEqualTo("skipped");
        assertThat(metaMap.get("sub_agent")).isEqualTo("测试子智能体");
        assertThat(((List<?>) metaMap.get("skills"))).hasSize(1);
        assertThat(shared.get("customer")).isEqualTo(metaMap);
    }

    @Test
    void buildQueryShouldLimitToRegisteredSkills() {
        ReActAgent placeholder = new ReActAgent(new AgentCard("test-agent", "test-agent", "test"));
        SubAgentComponent c = new SubAgentComponent(placeholder, "客户调查子智能体",
                List.of("客户"), List.of("customer-basic-review", "customer-litigation-review"),
                new ConcurrentHashMap<>(), "customer");
        String query = c.buildQuery("AP1", "客户信息、企业信息");
        assertThat(query).contains("审批单号：AP1");
        assertThat(query).contains("调查任务：客户信息、企业信息");
        assertThat(query).contains("你只负责执行以下 skill：customer-basic-review、customer-litigation-review");
        assertThat(query).contains("不要分析其他领域的 skill");
        assertThat(query).contains("只输出 JSON 汇总");
    }

    @Test
    void buildQueryShouldFallbackToFullSurveyForEmptyTask() {
        ReActAgent placeholder = new ReActAgent(new AgentCard("test-agent", "test-agent", "test"));
        SubAgentComponent c = new SubAgentComponent(placeholder, "客户调查子智能体",
                List.of("客户"), List.of("skill-a"), new ConcurrentHashMap<>(), "customer");
        assertThat(c.buildQuery("AP2", "")).contains("调查任务：全量调查");
    }

    /** 返回预设结果、不真正调 LLM 的 stub agent。 */
    static class StubAgent extends ReActAgent {
        private final Map<String, Object> result;

        StubAgent(Map<String, Object> result) {
            super(new AgentCard("stub-agent", "stub-agent", "stub"));
            this.result = result;
        }

        @Override
        public Object invoke(Object inputs, com.openjiuwen.core.session.AgentSessionApi session) {
            return result;
        }
    }

    @Test
    void shouldAddWarningWhenOutputTruncated() {
        Map<String, Object> shared = new ConcurrentHashMap<>();
        StubAgent stub = new StubAgent(Map.of(
                "output", "被截断的原始文本 {\"sub_agent\":\"客户",
                "finish_reason", "length"));
        SubAgentComponent c = new SubAgentComponent(stub, "客户调查子智能体",
                List.of("客户"), List.of("skill-a"), shared, "customer");
        Object meta = c.invoke(Map.of("approvalNo", "AP1", "task", "客户调查"),
                (com.openjiuwen.core.session.BaseSession) null, null);
        @SuppressWarnings("unchecked")
        Map<String, Object> metaMap = (Map<String, Object>) meta;
        assertThat(metaMap.get("status")).isEqualTo("completed");
        assertThat(String.valueOf(metaMap.get("warning"))).contains("截断").contains("length");
    }

    @Test
    void shouldParseResultWithoutWarningWhenFinishReasonStop() {
        Map<String, Object> shared = new ConcurrentHashMap<>();
        StubAgent stub = new StubAgent(Map.of(
                "output", "{\"sub_agent\":\"客户调查子智能体\",\"skills\":[],\"summary\":\"ok\"}",
                "finish_reason", "stop"));
        SubAgentComponent c = new SubAgentComponent(stub, "客户调查子智能体",
                List.of("客户"), List.of("skill-a"), shared, "customer");
        Object meta = c.invoke(Map.of("approvalNo", "AP1", "task", "客户调查"),
                (com.openjiuwen.core.session.BaseSession) null, null);
        @SuppressWarnings("unchecked")
        Map<String, Object> metaMap = (Map<String, Object>) meta;
        assertThat(metaMap.get("status")).isEqualTo("completed");
        assertThat(metaMap.get("warning")).isNull();
        assertThat(metaMap.get("result")).isInstanceOf(Map.class);
        assertThat(metaMap.get("summary")).isEqualTo("ok");
    }
}
