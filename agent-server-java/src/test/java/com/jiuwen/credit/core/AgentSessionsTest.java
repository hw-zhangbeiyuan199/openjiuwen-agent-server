package com.jiuwen.credit.core;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AgentSessions 单测：验证 agent_hint 的 env 覆盖注入（session_id 每次唯一、
 * parent 自引用）、KVCacheRuntime 按 AgentHint 开关注入/缺省，及会话释放幂等安全。
 *
 * <p>会话上下文防串扰回归：框架 ContextEngine 以 sessionId 池化 ModelContext，
 * 单例 agent + 同一 approvalNo 二次执行命中旧池会带上完整历史（生产缺陷根因），
 * AgentSessions 在 create/close 双向清理，保证每次执行从空上下文开始。</p>
 */
class AgentSessionsTest {

    private static ReActAgent agent(boolean kvCacheEnabled) {
        ReActAgent agent = new ReActAgent(new AgentCard("test-agent", "测试智能体", "仅用于单测"));
        ReActAgentConfig config = new ReActAgentConfig();
        config.setEnableKvCacheAffinity(kvCacheEnabled);
        agent.configure(config);
        return agent;
    }

    @Test
    void sessionIdShouldStayApprovalNo() {
        AgentSessions.KvSession kv = AgentSessions.create("GF20260101-001", agent(false));
        assertThat(kv.session().getSessionId()).isEqualTo("GF20260101-001");
    }

    @Test
    void hintSessionIdShouldBeUniquePerSession() {
        AgentSessions.KvSession kv1 = AgentSessions.create("GF20260101-001", agent(false));
        AgentSessions.KvSession kv2 = AgentSessions.create("GF20260101-001", agent(false));

        String cacheId1 = kv1.session().getCacheIdentity().cacheId();
        String cacheId2 = kv2.session().getCacheIdentity().cacheId();

        // 每次会话唯一，且不等于业务 sessionId
        assertThat(cacheId1).isNotEqualTo(cacheId2);
        assertThat(cacheId1).isNotEqualTo("GF20260101-001");
        assertThat(cacheId2).isNotEqualTo("GF20260101-001");
    }

    @Test
    void parentSessionIdShouldSelfReference() {
        AgentSessions.KvSession kv = AgentSessions.create("GF20260101-001", agent(false));
        assertThat(kv.session().getCacheIdentity().parentCacheId())
                .isEqualTo(kv.session().getCacheIdentity().cacheId());
    }

    @Test
    void runtimeShouldBePresentWhenKvCacheEnabled() {
        AgentSessions.KvSession kv = AgentSessions.create("GF20260101-001", agent(true));
        assertThat(kv.runtime()).isNotNull();
        assertThat(kv.session().getKvCacheRuntime()).isPresent();
    }

    @Test
    void runtimeShouldBeAbsentWhenKvCacheDisabled() {
        AgentSessions.KvSession kv = AgentSessions.create("GF20260101-001", agent(false));
        assertThat(kv.runtime()).isNull();
        assertThat(kv.session().getKvCacheRuntime()).isEmpty();
    }

    @Test
    void closeShouldBeSafeWithoutBindingsAndIdempotent() {
        // 无模型调用的会话：无租约无绑定，释放为空转；重复 close 幂等安全
        AgentSessions.KvSession kv = AgentSessions.create("GF20260101-001", agent(true));
        AgentSession session = kv.session();
        kv.close();
        kv.close();
        // 释放后 sessionId 与 cacheIdentity 不受影响
        assertThat(session.getSessionId()).isEqualTo("GF20260101-001");
        assertThat(session.getCacheIdentity().cacheId()).isNotBlank();
    }

    @Test
    void contextShouldNotCarryOverAcrossKvSessionsForSameApproval() {
        // 生产缺陷根因回归：同一单例 agent + 同一 approvalNo 二次执行，
        // 第二次不得带上第一次的对话历史
        ReActAgent agent = agent(false);
        String approvalNo = "GF20260101-001";

        try (AgentSessions.KvSession first = AgentSessions.create(approvalNo, agent)) {
            ModelContext ctx1 = agent.initContext(first.session());
            ctx1.addMessages(new UserMessage("first-execution-marker")).toCompletableFuture().join();
        }

        try (AgentSessions.KvSession second = AgentSessions.create(approvalNo, agent)) {
            ModelContext ctx2 = agent.initContext(second.session());
            assertThat(ctx2.getMessages(null, true))
                    .extracting(BaseMessage::getContentAsString)
                    .noneMatch(content -> content.contains("first-execution-marker"));
        }
    }

    @Test
    void createShouldClearStaleContextLeftByInterruptedExecution() {
        // 模拟上次执行异常中断（KvSession 未 close）：create 的前置清理须兜底
        ReActAgent agent = agent(false);
        String approvalNo = "GF20260101-001";

        AgentSessions.KvSession stale = AgentSessions.create(approvalNo, agent);
        agent.initContext(stale.session())
                .addMessages(new UserMessage("stale-execution-marker")).toCompletableFuture().join();

        try (AgentSessions.KvSession fresh = AgentSessions.create(approvalNo, agent)) {
            ModelContext freshCtx = agent.initContext(fresh.session());
            assertThat(freshCtx.getMessages(null, true))
                    .extracting(BaseMessage::getContentAsString)
                    .noneMatch(content -> content.contains("stale-execution-marker"));
        }
    }

    @Test
    void frameworkContextPoolShouldReuseContextForBareSessionWithSameId() {
        // 文档化框架行为（防串扰清理的存在依据）：同 sessionId 新建裸 AgentSession
        // 并不会得到新上下文——池按 sessionId_contextId 命中旧实例
        ReActAgent agent = agent(false);
        String approvalNo = "GF20260101-001";

        try (AgentSessions.KvSession kv = AgentSessions.create(approvalNo, agent)) {
            ModelContext pooled = agent.initContext(kv.session());
            AgentSession bare = new AgentSession(approvalNo, Map.of(), agent.getCard(),
                    null, true, Map.of(), null);
            assertThat(agent.initContext(bare)).isSameAs(pooled);
        }
    }

    /**
     * 端到端边界回归（复现生产缺陷现象）：真实 ReAct 循环 + 桩 Model 拦截
     * 发往 LLM 的请求 messages。同一单例 agent、同一 approvalNo 连续两次执行，
     * 第二次请求不得包含第一次执行的任何对话内容（生产 trace 中第二次请求
     * 带上了第一次的完整 user/tool_calls/tool 历史即此缺陷）。
     */
    @Test
    void llmRequestOfSecondExecutionShouldNotContainFirstConversation() {
        RecordingModelClient recorder = new RecordingModelClient();
        ReActAgent agent = agent(false);
        agent.setLlm(new Model(recorder));
        String approvalNo = "AP2026042200008";

        for (int round = 1; round <= 2; round++) {
            Map<String, Object> inputs = Map.of(
                    "query", "审批单号：AP。第" + round + "次执行 marker-run-" + round,
                    "conversation_id", approvalNo);
            try (AgentSessions.KvSession kv = AgentSessions.create(approvalNo, agent)) {
                agent.invoke(inputs, kv.session());
            }
        }

        assertThat(recorder.calls).hasSize(2);
        String firstRequest = joinContents(recorder.calls.get(0));
        String secondRequest = joinContents(recorder.calls.get(1));
        assertThat(firstRequest).contains("marker-run-1");
        assertThat(secondRequest)
                .contains("marker-run-2")
                .doesNotContain("marker-run-1");
    }

    /** 捕获每次 invoke 收到的请求 messages（即序列化发往 LLM 的消息数组），返回固定文本答案。 */
    static final class RecordingModelClient implements Model.ModelClient {
        final List<List<BaseMessage>> calls = new CopyOnWriteArrayList<>();

        @Override
        public CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages, ModelInvokeOptions options) {
            calls.add(List.copyOf(messages));
            AssistantMessage answer = new AssistantMessage("{\"summary\":\"stub-ok\"}");
            answer.setFinishReason("stop");
            return CompletableFuture.completedFuture(answer);
        }
    }

    private static String joinContents(List<BaseMessage> messages) {
        StringBuilder sb = new StringBuilder();
        for (BaseMessage message : messages) {
            sb.append(message.getContentAsString()).append('\n');
        }
        return sb.toString();
    }
}
