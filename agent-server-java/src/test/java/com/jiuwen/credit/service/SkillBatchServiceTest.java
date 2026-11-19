package com.jiuwen.credit.service;

import com.jiuwen.credit.config.AgentProperties;
import com.jiuwen.credit.config.AppProperties;
import com.jiuwen.credit.config.LlmProperties;
import com.jiuwen.credit.core.AgentBuilderFactory;
import com.jiuwen.credit.dto.SkillBatchResponse;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** SkillBatchService 批量并行聚合逻辑测试（stub agent，不调 LLM）。 */
class SkillBatchServiceTest {

    private SkillBatchService service;
    private AgentProperties agentProperties;
    private AgentBuilderFactory factory;
    private final Map<String, Object> stubResults = new LinkedHashMap<>();

    @BeforeEach
    void setUp() {
        agentProperties = new AgentProperties();
        agentProperties.getSkillBatch().setPoolSize(4);
        agentProperties.getSkillBatch().setExecuteTimeout(5);
        // 只为 partition() 提供 skills 目录；buildSkillAgent 已在测试子类中覆写
        factory = new AgentBuilderFactory(null, null, null, new AppProperties(), null, null, null, null);
        LlmProperties llm = new LlmProperties();
        llm.setApiKey("k");
        llm.setApiBase("http://localhost/v1");
        llm.setModelName("stub-model");
        service = new TestService(llm);
        service.initPool();
        stubResults.clear();
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdownPool();
        }
    }

    /** 覆写 buildSkillAgent 返回 stub 的测试子类。 */
    class TestService extends SkillBatchService {
        TestService(LlmProperties llm) {
            super(factory, llm, agentProperties);
        }

        @Override
        public ReActAgent buildSkillAgent(String skill) {
            Object result = stubResults.get(skill);
            if (result instanceof ReActAgent agent) {
                return agent;
            }
            return new StubAgent(result);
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
            super(new AgentCard("stub-" + skillCounter.incrementAndGet(), "stub", "stub"));
            this.result = result;
            this.sleepMillis = sleepMillis;
        }

        private static final java.util.concurrent.atomic.AtomicInteger skillCounter =
                new java.util.concurrent.atomic.AtomicInteger();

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
            if (result instanceof RuntimeException runtime) {
                throw runtime;
            }
            return result;
        }

        /** 对齐 BaseAgent 默认语义：同步执行一次，结果以单元素迭代器返回（runAgent 走 stream 消费）。 */
        @Override
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> modes) {
            Object result = invoke(inputs, session);
            return result == null ? Collections.emptyIterator() : List.of(result).iterator();
        }
    }

    @Test
    void shouldAggregateCompletedSkillsInRequestOrder() {
        stubResults.put("customer-basic-review",
                Map.of("output", "{\"skill_name\":\"customer-basic-review\",\"summary\":\"ok\",\"risk_hints\":[\"h1\"]}",
                        "finish_reason", "stop"));
        stubResults.put("guarantee-review", Map.of("output", "{\"summary\":\"g ok\"}"));
        Map<String, Object> output = service.executeAll("AP1", "",
                List.of("guarantee-review", "no-such-skill", "customer-basic-review"));
        assertThat(output.get("approvalNo")).isEqualTo("AP1");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> skills = (List<Map<String, Object>>) output.get("skills");
        // 请求顺序保留：guarantee、not_found、customer
        assertThat(skills).hasSize(3);
        assertThat(skills.get(0).get("skill_name")).isEqualTo("guarantee-review");
        assertThat(skills.get(0).get("status")).isEqualTo("completed");
        assertThat(skills.get(0).get("summary")).isEqualTo("g ok");
        assertThat(skills.get(1).get("status")).isEqualTo("not_found");
        assertThat(String.valueOf(skills.get(1).get("reason"))).contains("可用 skill").contains("customer-basic-review");
        assertThat(skills.get(2).get("skill_name")).isEqualTo("customer-basic-review");
        @SuppressWarnings("unchecked")
        List<Object> riskHints = (List<Object>) skills.get(2).get("risk_hints");
        assertThat(riskHints).containsExactly("h1");
        assertThat(output.get("summary")).isEqualTo("共 3 个 skill：2 完成，0 失败，1 未找到");
        assertThat(output.get("elapsed_ms")).isInstanceOf(Long.class);
    }

    @Test
    void shouldIsolateSingleSkillError() {
        stubResults.put("guarantee-review", new IllegalStateException("模型调用失败"));
        stubResults.put("customer-basic-review", Map.of("output", "{\"summary\":\"ok\"}"));
        Map<String, Object> output = service.executeAll("AP1", null,
                List.of("guarantee-review", "customer-basic-review"));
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
        stubResults.put("customer-basic-review",
                Map.of("output", "截断文本 {\"skill_name\":", "finish_reason", "length"));
        Map<String, Object> output = service.executeAll("AP1", "", List.of("customer-basic-review"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> skills = (List<Map<String, Object>>) output.get("skills");
        assertThat(skills.get(0).get("status")).isEqualTo("completed");
        assertThat(String.valueOf(skills.get(0).get("warning"))).contains("截断").contains("length");
    }

    @Test
    void shouldTimeoutWhenOverallExceeded() {
        agentProperties.getSkillBatch().setExecuteTimeout(1);
        stubResults.put("guarantee-review", new StubAgent(Map.of("output", "{\"summary\":\"slow\"}"), 5000));
        assertThatThrownBy(() -> service.executeAll("AP1", "", List.of("guarantee-review")))
                .isInstanceOf(SurveyTimeoutException.class)
                .hasMessageContaining("超时")
                .hasMessageContaining("AP1");
    }

    @Test
    void shouldPartitionSkillsAgainstAvailableList() {
        SkillBatchService.SkillPartition partition = service.partition(
                List.of("guarantee-review", "ghost-skill"));
        assertThat(partition.valid()).containsExactly("guarantee-review");
        assertThat(partition.notFound()).containsOnlyKeys("ghost-skill");
    }

    @Test
    void runAgentShouldConsumeStreamResultAndAssembleMeta() throws Exception {
        // runAgent 走 stream 消费路径（SkillBatchServiceTest 环境缺 skill 目录时 invokeSkill 不可达，
        // 直接以包可见 runAgent + stub 验证流式结果聚合）
        ReActAgent stub = new StubAgent(Map.of(
                "output", "{\"skill_name\":\"guarantee-review\",\"summary\":\"g ok\"}",
                "finish_reason", "stop"));
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("skill_name", "guarantee-review");
        Map<String, Object> assembled = service.runAgent(stub, "guarantee-review", "AP1", "", meta);
        assertThat(assembled.get("status")).isEqualTo("completed");
        assertThat(assembled.get("summary")).isEqualTo("g ok");
        assertThat(assembled.get("result")).isInstanceOf(Map.class);
        assertThat(assembled.get("warning")).isNull();
    }

    @Test
    void runAgentShouldWarnWhenStreamResultTruncated() throws Exception {
        ReActAgent stub = new StubAgent(Map.of("output", "截断文本", "finish_reason", "length"));
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("skill_name", "guarantee-review");
        Map<String, Object> assembled = service.runAgent(stub, "guarantee-review", "AP1", "", meta);
        assertThat(assembled.get("status")).isEqualTo("completed");
        assertThat(String.valueOf(assembled.get("warning"))).contains("截断").contains("length");
    }

    @Test
    void runAgentShouldUnwrapOutputSchemaAnswerChunk() throws Exception {
        // 真实框架流式末尾 chunk 形态：OutputSchema("answer", 0, {output, result_type, finish_reason})，
        // consumeStream 需解包 payload 才能取到结果（否则 result 为空串）
        ReActAgent stub = new StubAgent(new OutputSchema("answer", 0, Map.of(
                "output", "{\"skill_name\":\"guarantee-review\",\"summary\":\"g ok\"}",
                "result_type", "answer",
                "finish_reason", "stop")));
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("skill_name", "guarantee-review");
        Map<String, Object> assembled = service.runAgent(stub, "guarantee-review", "AP1", "", meta);
        assertThat(assembled.get("status")).isEqualTo("completed");
        assertThat(assembled.get("summary")).isEqualTo("g ok");
        assertThat(assembled.get("result")).isInstanceOf(Map.class);
    }

    @Test
    void runAgentShouldFallbackToInvokeWhenStreamFails() throws Exception {
        // 框架对"流读取取消"类错误中止重试——应用层降级：stream 抛异常 → invoke 兜底（新会话）
        ReActAgent stub = new StubAgent(Map.of(
                "output", "{\"skill_name\":\"x\",\"summary\":\"invoke ok\"}",
                "finish_reason", "stop")) {
            @Override
            public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> modes) {
                throw new RuntimeException("model stream read cancelled");
            }
        };
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("skill_name", "x");
        Map<String, Object> assembled = service.runAgent(stub, "x", "AP1", "", meta);
        assertThat(assembled.get("status")).isEqualTo("completed");
        assertThat(assembled.get("summary")).isEqualTo("invoke ok");
        assertThat(assembled.get("result")).isInstanceOf(Map.class);
    }

    @Test
    void shouldRejectEmptySkillList() {
        assertThatThrownBy(() -> service.execute("AP1", "", List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("skills 不能为空");
        assertThatThrownBy(() -> service.execute("AP1", "", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.execute("AP1", "", java.util.Arrays.asList("  ", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("skills 不能为空");
    }

    @Test
    void shouldDeduplicateRequestedSkills() {
        stubResults.put("guarantee-review", Map.of("output", "{\"summary\":\"ok\"}"));
        SkillBatchResponse response = service.execute("AP1", "",
                List.of("guarantee-review", "guarantee-review"));
        @SuppressWarnings("unchecked")
        Map<String, Object> output = (Map<String, Object>) response.output();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> skills = (List<Map<String, Object>>) output.get("skills");
        assertThat(skills).hasSize(1);
        assertThat(output.get("summary")).isEqualTo("共 1 个 skill：1 完成，0 失败");
    }

    @Test
    void commonPromptShouldBeGenericForAllSkills() {
        String prompt = SkillBatchService.COMMON_SYSTEM_PROMPT;
        assertThat(prompt)
                .contains("skill 执行智能体")
                .contains("read_file")
                .contains("get_data_by_topics")
                .contains("只输出 JSON");
        // 模板不含任何具体 skill 名/领域名（保证所有 agent 的 system 完全一致）
        assertThat(prompt).doesNotContain("customer").doesNotContain("企业").doesNotContain("担保");
    }

    @Test
    void queryShouldCarrySkillNameAndBusinessId() {
        String query = service.buildQuery("customer-basic-review", "AP1", "客户信息调查");
        assertThat(query)
                .contains("审批单号：AP1")
                .contains("调查任务：客户信息调查")
                .contains("执行 skill「customer-basic-review」");
        assertThat(service.buildQuery("s", "AP2", null)).contains("调查任务：全量调查");
    }
}
