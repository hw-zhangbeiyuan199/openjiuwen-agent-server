package com.jiuwen.credit.service;

import com.jiuwen.credit.config.AgentProperties;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** SkillExecutorService 并行聚合逻辑测试（stub agent，不调 LLM）。 */
class SkillExecutorServiceTest {

    private SkillExecutorService service;
    private AgentProperties agentProperties;

    @BeforeEach
    void setUp() {
        agentProperties = new AgentProperties();
        agentProperties.getSkillExecutor().setPoolSize(4);
        agentProperties.getSkillExecutor().setExecuteTimeout(5);
        service = new SkillExecutorService(null, null, null, agentProperties);
        service.initPool();
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdownPool();
        }
    }

    /** 返回预设结果、不真正调 LLM 的 stub agent。 */
    static class StubAgent extends ReActAgent {
        private final Object result;
        private final long sleepMillis;

        StubAgent(Object result) {
            this(result, 0);
        }

        StubAgent(Object result, long sleepMillis) {
            super(new AgentCard("stub-" + System.nanoTime(), "stub", "stub"));
            this.result = result;
            this.sleepMillis = sleepMillis;
        }

        @Override
        public Object invoke(Object inputs, AgentSessionApi session) {
            if (sleepMillis > 0) {
                try {
                    Thread.sleep(sleepMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            }
            return result;
        }
    }

    private static Map<String, SkillExecutorService.SkillAgent> agents(SkillExecutorService.SkillAgent... entries) {
        Map<String, SkillExecutorService.SkillAgent> map = new LinkedHashMap<>();
        for (SkillExecutorService.SkillAgent entry : entries) {
            map.put(entry.skillName(), entry);
        }
        return map;
    }

    private static SkillExecutorService.SkillAgent agent(String skillName, Object result) {
        return new SkillExecutorService.SkillAgent(new StubAgent(result), skillName, "客户调查子智能体");
    }

    @Test
    void shouldAggregateCompletedSkillResults() {
        Object json = "{\"skill_name\":\"customer-basic-review\",\"conclusion\":\"APPROVED\","
                + "\"summary\":\"ok\",\"risk_hints\":[\"h1\"]}";
        Map<String, Object> output = service.executeAll(
                agents(agent("customer-basic-review", Map.of("output", json, "finish_reason", "stop")),
                        agent("customer-litigation-review", Map.of("output", "{\"summary\":\"lit ok\"}"))),
                "AP1", "");
        assertThat(output.get("approvalNo")).isEqualTo("AP1");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> skills = (List<Map<String, Object>>) output.get("skills");
        assertThat(skills).hasSize(2);
        assertThat(output.get("summary")).isEqualTo("共 2 个 skill：2 完成，0 失败");
        assertThat(output.get("elapsed_ms")).isInstanceOf(Long.class);

        Map<String, Object> first = skills.get(0);
        assertThat(first.get("skill_name")).isEqualTo("customer-basic-review");
        assertThat(first.get("sub_agent")).isEqualTo("客户调查子智能体");
        assertThat(first.get("status")).isEqualTo("completed");
        assertThat(first.get("result")).isInstanceOf(Map.class);
        assertThat(first.get("summary")).isEqualTo("ok");
        @SuppressWarnings("unchecked")
        List<Object> riskHints = (List<Object>) first.get("risk_hints");
        assertThat(riskHints).containsExactly("h1");
    }

    @Test
    void shouldIsolateSingleSkillError() {
        SkillExecutorService.SkillAgent failing = new SkillExecutorService.SkillAgent(
                new StubAgent(null) {
                    @Override
                    public Object invoke(Object inputs, AgentSessionApi session) {
                        throw new IllegalStateException("模型调用失败");
                    }
                }, "bad-skill", "企业调查子智能体");
        Map<String, Object> output = service.executeAll(
                agents(failing, agent("good-skill", Map.of("output", "{\"summary\":\"ok\"}"))),
                "AP1", null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> skills = (List<Map<String, Object>>) output.get("skills");
        assertThat(skills).hasSize(2);
        assertThat(skills.get(0).get("status")).isEqualTo("error");
        assertThat(String.valueOf(skills.get(0).get("reason"))).contains("模型调用失败");
        assertThat(skills.get(1).get("status")).isEqualTo("completed");
        assertThat(output.get("summary")).isEqualTo("共 2 个 skill：1 完成，1 失败");
    }

    @Test
    void shouldWarnWhenOutputTruncated() {
        Map<String, Object> output = service.executeAll(
                agents(agent("customer-basic-review",
                        Map.of("output", "截断文本 {\"skill_name\":", "finish_reason", "length"))),
                "AP1", "");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> skills = (List<Map<String, Object>>) output.get("skills");
        assertThat(skills.get(0).get("status")).isEqualTo("completed");
        assertThat(String.valueOf(skills.get(0).get("warning"))).contains("截断").contains("length");
    }

    @Test
    void shouldTimeoutWhenOverallExceeded() {
        agentProperties.getSkillExecutor().setExecuteTimeout(1);
        Map<String, Object> output = null;
        try {
            output = service.executeAll(
                    agents(new SkillExecutorService.SkillAgent(
                            new StubAgent(Map.of("output", "{\"summary\":\"slow\"}"), 5000),
                            "slow-skill", "客户调查子智能体")),
                    "AP1", "");
        } catch (SurveyTimeoutException expected) {
            assertThat(expected.getMessage()).contains("超时").contains("AP1");
            return;
        }
        throw new AssertionError("期望超时异常");
    }

    @Test
    void skillPromptShouldBindSingleSkill() {
        String prompt = service.buildSkillPrompt("客户调查子智能体", "customer-basic-review");
        assertThat(prompt)
                .contains("客户调查子智能体领域的 skill 执行智能体")
                .contains("只负责执行 skill「customer-basic-review」")
                .contains("read_file")
                .contains("get_data_by_topics")
                .contains("\"skill_name\":\"customer-basic-review\"")
                .contains("只输出 JSON");
    }

    @Test
    void queryShouldCarryApprovalNoAndTask() {
        String query = service.buildQuery("customer-basic-review", "AP1", "客户信息调查");
        assertThat(query)
                .contains("审批单号：AP1")
                .contains("调查任务：客户信息调查")
                .contains("执行 skill「customer-basic-review」");
        assertThat(service.buildQuery("s", "AP2", ""))
                .contains("调查任务：全量调查");
        assertThat(service.buildQuery("s", "AP3", null))
                .contains("调查任务：全量调查");
    }
}
