package com.jiuwen.credit.core;

import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.kvcache.KVCacheConfig;
import com.openjiuwen.core.kvcache.KVCacheMetadata;
import com.openjiuwen.core.kvcache.KVCacheRuntime;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import lombok.extern.slf4j.Slf4j;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * AgentSession 统一创建入口。
 *
 * <p>sessionId 保持审批单号 approvalNo（{@code get_data_by_topics} 取数路由与
 * Langfuse session 分组均依赖它）；agent_hint 的 session_id/parent_session_id 则经框架
 * env 覆盖机制注入<strong>每次会话唯一的 UUID</strong>（同一会话内多轮推理共享，
 * 跨会话/跨执行不同），二者互不影响。</p>
 *
 * <p><b>会话上下文防串扰</b>：框架 ContextEngine 以 {@code sessionId_contextId} 在
 * agent 内池化 ModelContext——agent 为应用级单例且 sessionId 恒为 approvalNo，同一单号
 * 再次执行（或同请求内流式失败降级重试）会命中旧池并<strong>带上上次完整对话历史</strong>。
 * 故 {@link #create} 前置清理、{@link KvSession#close()} 收尾清理该 approvalNo 的全部
 * 池化上下文（clearContext(null, approvalNo)），保证每次执行从空上下文开始且不驻留内存。</p>
 *
 * <p><b>KVCacheRuntime 补齐</b>（对齐官方示例 28_credit_review_agent_hint）：AgentHint
 * 开启（agent config 的 enableKvCacheAffinity）时创建 {@link KVCacheRuntime} 绑定
 * {@code agent::getLlm}（懒构建自 config 的 Model），经 7 参构造器注入会话——每轮
 * 模型调用的 KV cache 租约（begin/endInference）随之真正生效；会话结束经
 * {@link KvSession#close()} <strong>显式同步</strong>释放 KV cache（releaseKvc →
 * Model.evictKvc，join 等待并以 INFO 打印 released 返回结果供对账确认），再关闭
 * runtime 自有的 daemon 执行器。关闭时 runtime=null，租约与释放均空转，行为不变。</p>
 */
@Slf4j
public final class AgentSessions {

    /** KV cache 管理（prepare/evict/close）动作超时秒数，对齐官方示例。 */
    private static final double KVC_ACTION_TIMEOUT_SECONDS = 5.0;
    private static final double KVC_EVICT_TIMEOUT_SECONDS = 5.0;
    private static final double KVC_CLOSE_TIMEOUT_SECONDS = 5.0;
    private static final long RELEASE_TIMEOUT_SECONDS = 30;
    private static final long RUNTIME_CLOSE_TIMEOUT_SECONDS = 10;

    private AgentSessions() {
    }

    /** 会话与其专属 KVCacheRuntime 的组合，try-with-resources 结束时统一释放。 */
    public record KvSession(AgentSession session, KVCacheRuntime runtime, ReActAgent agent)
            implements AutoCloseable {

        /**
         * 会话结束释放：清理该 sessionId 在 agent ContextEngine 池中的会话上下文
         * （防止单例 agent 下次同单号执行带上本次历史），显式同步释放 KV cache 并
         * 打印返回结果（见 {@link #releaseKvCache()}），再关闭 runtime 自有的
         * daemon 执行器（kvc-action / kvc-timeout）。runtime 为 null（AgentHint 关闭）
         * 时后两步空转。
         */
        @Override
        public void close() {
            releaseConversationContext(agent, session.getSessionId());
            releaseKvCache();
            if (runtime != null) {
                try {
                    runtime.close().orTimeout(RUNTIME_CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS).join();
                } catch (Exception e) {
                    log.warn("KVCacheRuntime 关闭异常（忽略）: {}", e.getMessage());
                }
            }
        }

        /**
         * 显式同步释放 KV cache，并以 INFO 打印返回结果确认服务端 evict 是否生效。
         *
         * <p>releaseKvc() 返回 Boolean：true=服务端 evict 成功；false=本会话无 KV 绑定
         * （未发生模型推理）/已释放过（幂等）/evict 失败或超时（框架已另记 warning，
         * 原因不可从返回值区分）。显式 join 等待：框架 waitForAll 自带
         * action+evict 超时（5+5s），app 层 RELEASE_TIMEOUT_SECONDS 兜底，不会无限挂起。
         * AgentHint 关闭（runtime=null）时无 KV cache 可释放，直接跳过，不打印误导性日志。</p>
         */
        private void releaseKvCache() {
            if (runtime == null) {
                return;
            }
            long start = System.currentTimeMillis();
            try {
                Boolean released = session.releaseKvc()
                        .orTimeout(RELEASE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .join();
                log.info("KV cache 释放结果: sessionId={}, cacheId={}, released={}, 耗时={}ms",
                        session.getSessionId(), session.getCacheIdentity().cacheId(),
                        released, System.currentTimeMillis() - start);
            } catch (Exception e) {
                log.warn("KV cache 释放异常（忽略）: sessionId={}, 耗时={}ms, {}",
                        session.getSessionId(), System.currentTimeMillis() - start, e.getMessage());
            }
        }
    }

    /**
     * 创建携带 agent_hint 唯一 session_id 的会话；AgentHint 开启时附带 KVCacheRuntime。
     *
     * <p>创建时前置清理该 approvalNo 的池化会话上下文（见类注释“会话上下文防串扰”），
     * 覆盖上次执行异常中断残留、以及同请求内流式失败降级重试两类串扰场景。</p>
     *
     * @param approvalNo 审批单号（作为 sessionId，取数路由用）
     * @param agent      执行该会话的智能体（提供 card、llm 与 AgentHint 开关）
     */
    public static KvSession create(String approvalNo, ReActAgent agent) {
        boolean enabled = agent.getConfig() instanceof ReActAgentConfig config
                && config.isEnableKvCacheAffinity();
        KVCacheRuntime runtime = enabled
                ? new KVCacheRuntime(new KVCacheConfig(KVC_ACTION_TIMEOUT_SECONDS,
                KVC_EVICT_TIMEOUT_SECONDS, KVC_CLOSE_TIMEOUT_SECONDS), agent::getLlm)
                : null;
        releaseConversationContext(agent, approvalNo);
        String hintSessionId = UUID.randomUUID().toString();
        AgentSession session = new AgentSession(approvalNo, Map.of(
                KVCacheMetadata.KV_CACHE_AFFINITY_SESSION_ID_ENV, hintSessionId,
                KVCacheMetadata.KV_CACHE_AFFINITY_PARENT_SESSION_ID_ENV, hintSessionId),
                agent.getCard(), null, true, Map.of(), runtime);
        return new KvSession(session, runtime, agent);
    }

    /**
     * 清理 sessionId 在 agent ContextEngine 池中的全部会话上下文。
     * clearContext(null, sessionId) 只移除该单号的池条目，不影响其他单号；
     * 引擎缺失或清理异常均降级为 warn 日志，不影响主流程。
     */
    private static void releaseConversationContext(ReActAgent agent, String sessionId) {
        if (agent == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            ContextEngine engine = agent.getContextEngine();
            if (engine != null) {
                engine.clearContext(null, sessionId);
            }
        } catch (Exception e) {
            log.warn("会话上下文清理失败（忽略）: sessionId={}, {}", sessionId, e.getMessage());
        }
    }
}
