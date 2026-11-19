package com.jiuwen.credit.service;

import com.jiuwen.credit.config.AgentProperties;
import com.jiuwen.credit.config.LlmProperties;
import com.jiuwen.credit.core.AgentBuilderFactory;
import com.jiuwen.credit.core.AgentResults;
import com.jiuwen.credit.core.AgentSessions;
import com.jiuwen.credit.core.JsonExtractor;
import com.jiuwen.credit.core.SubAgentConfig;
import com.jiuwen.credit.core.SubAgentConfigLoader;
import com.jiuwen.credit.dto.SkillExecuteResponse;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * “按 skill 并行执行”智能体服务：每个 skill 绑定一个 ReActAgent，
 * 经线程池（默认 50，{@code agent.skill-executor.pool-size} 可配）并行启动全部
 * agent，收集结果并汇总输出。
 *
 * <ul>
 *   <li>skill 集合 = sub-agents.yml 中启用的 skill 清单（拍平 4 个子智能体，当前 7 个）</li>
 *   <li>agent 构建复用 AgentBuilderFactory（SysOperation/read_file/get_data_by_topics/
 *       skill 渐进式注册/Langfuse 遥测/全局 AgentHint 开关全部继承）</li>
 *   <li>sessionId = approvalNo（get_data_by_topics 取数路由）；agent_hint.session_id
 *       经 AgentSessions env 注入为每次会话唯一 UUID</li>
 *   <li>单 skill 异常隔离（status=error，不影响其他 skill）；整体超时→504</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SkillExecutorService {

    private final AgentBuilderFactory agentBuilderFactory;
    private final SubAgentConfigLoader subAgentConfigLoader;
    private final LlmProperties llmProperties;
    private final AgentProperties agentProperties;

    private volatile Map<String, SkillAgent> agents;
    private ThreadPoolTaskExecutor executor;

    /** skill 执行智能体（skill ↔ ReActAgent 一对一绑定）。 */
    public record SkillAgent(ReActAgent agent, String skillName, String subAgentName) {
    }

    @PostConstruct
    void initPool() {
        int size = Math.max(1, agentProperties.getSkillExecutor().getPoolSize());
        ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor();
        pool.setCorePoolSize(size);
        pool.setMaxPoolSize(size);
        pool.setQueueCapacity(100);
        pool.setThreadNamePrefix("skill-exec-");
        pool.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        pool.setWaitForTasksToCompleteOnShutdown(false);
        pool.setAwaitTerminationSeconds(5);
        pool.initialize();
        this.executor = pool;
        log.info("skill 并行执行线程池已初始化: size={}", size);
    }

    @PreDestroy
    void shutdownPool() {
        if (executor != null) {
            executor.shutdown();
            log.info("skill 并行执行线程池已关闭");
        }
    }

    /**
     * 获取（惰性构建）skill 执行智能体单例。构建不调用 LLM，
     * 冒烟测试可直接调用验证构建链路。
     */
    public synchronized Map<String, SkillAgent> getOrBuildSkillAgents() {
        if (agents == null) {
            Map<String, SkillAgent> built = new LinkedHashMap<>();
            for (SubAgentConfig cfg : subAgentConfigLoader.load().values()) {
                for (String skillName : cfg.getSkills()) {
                    ReActAgent agent = agentBuilderFactory.build(
                            "survey-skill-" + skillName,
                            skillName + " 执行智能体",
                            "并行执行 skill: " + skillName,
                            buildSkillPrompt(cfg.getName(), skillName),
                            List.of(skillName));
                    built.put(skillName, new SkillAgent(agent, skillName, cfg.getName()));
                }
            }
            log.info("skill 执行智能体构建完成: {}", built.keySet());
            this.agents = built;
        }
        return agents;
    }

    public SkillExecuteResponse execute(String approvalNo, String task) {
        if (!llmProperties.hasLlm()) {
            throw new IllegalArgumentException(
                    "LLM 未配置，请设置 llm.api-key / llm.api-base / llm.model-name（或环境变量 LLM_API_KEY/LLM_API_BASE/LLM_MODEL_NAME）");
        }
        Map<String, SkillAgent> skillAgents = getOrBuildSkillAgents();
        if (skillAgents.isEmpty()) {
            throw new SurveyExecutionException("无可用 skill（sub-agents.yml 未配置启用 skill）");
        }
        Map<String, Object> output = executeAll(skillAgents, approvalNo, task);
        return new SkillExecuteResponse(approvalNo, output);
    }

    /** 全部 skill agent 提交线程池并行执行，deadline 汇聚，聚合输出（包可见，便于单测）。 */
    Map<String, Object> executeAll(Map<String, SkillAgent> agents, String approvalNo, String task) {
        long start = System.currentTimeMillis();
        long timeoutSeconds = (long) Math.max(1, agentProperties.getSkillExecutor().getExecuteTimeout());

        Map<String, Future<Map<String, Object>>> futures = new LinkedHashMap<>();
        for (SkillAgent sa : agents.values()) {
            futures.put(sa.skillName(), executor.submit(() -> invokeSkillAgent(sa, approvalNo, task)));
        }

        List<Map<String, Object>> results = new ArrayList<>();
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        try {
            for (Map.Entry<String, Future<Map<String, Object>>> entry : futures.entrySet()) {
                long remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0) {
                    throw new java.util.concurrent.TimeoutException();
                }
                results.add(entry.getValue().get(remaining, TimeUnit.NANOSECONDS));
            }
        } catch (java.util.concurrent.TimeoutException e) {
            futures.values().forEach(f -> f.cancel(true));
            throw new SurveyTimeoutException(
                    "skill 并行执行超时（>" + timeoutSeconds + "s），approvalNo=" + approvalNo);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            futures.values().forEach(f -> f.cancel(true));
            throw new SurveyExecutionException("skill 执行被中断", e);
        } catch (ExecutionException e) {
            futures.values().forEach(f -> f.cancel(true));
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new SurveyExecutionException("skill 执行失败: " + cause.getMessage(), cause);
        }

        long completed = results.stream().filter(m -> "completed".equals(m.get("status"))).count();
        long failed = results.stream().filter(m -> "error".equals(m.get("status"))).count();

        Map<String, Object> output = new LinkedHashMap<>();
        output.put("approvalNo", approvalNo);
        output.put("skills", results);
        output.put("summary", "共 " + results.size() + " 个 skill：" + completed + " 完成，" + failed + " 失败");
        output.put("elapsed_ms", System.currentTimeMillis() - start);
        return output;
    }

    /** 单个 skill agent 执行（线程池内运行），异常隔离为 error meta。 */
    private Map<String, Object> invokeSkillAgent(SkillAgent sa, String approvalNo, String task) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("skill_name", sa.skillName());
        meta.put("sub_agent", sa.subAgentName());
        try {
            String query = buildQuery(sa.skillName(), approvalNo, task);
            Object result;
            // AgentHint 开启时会话携带 KVCacheRuntime，结束统一释放（幂等）
            try (AgentSessions.KvSession kvSession = AgentSessions.create(approvalNo, sa.agent())) {
                Map<String, Object> agentInputs = new LinkedHashMap<>();
                agentInputs.put("query", query);
                agentInputs.put("conversation_id", approvalNo);
                result = sa.agent().invoke(agentInputs, kvSession.session());
            }

            String output = AgentResults.extractOutput(result);
            String finishReason = AgentResults.extractString(result, "finish_reason");
            Object parsed = JsonExtractor.extractJsonNode(output);

            meta.put("status", "completed");
            if (AgentResults.isTruncated(finishReason)) {
                meta.put("warning", "LLM 输出被 max_tokens 截断（finish_reason=" + finishReason
                        + "），结果 JSON 可能不完整，请调大 llm.max-tokens");
                log.warn("skill {} 输出被截断（finish_reason={}，approvalNo={}），JSON 解析可能降级为原始文本",
                        sa.skillName(), finishReason, approvalNo);
            }
            meta.put("result", parsed != null ? parsed : output);
            if (parsed instanceof Map<?, ?> parsedMap) {
                meta.put("summary", parsedMap.get("summary"));
                if (parsedMap.get("risk_hints") != null) {
                    meta.put("risk_hints", parsedMap.get("risk_hints"));
                }
            }
        } catch (Exception e) {
            log.error("skill {} 执行异常（approvalNo={}）", sa.skillName(), approvalNo, e);
            meta.put("status", "error");
            meta.put("reason", e.getMessage() == null ? String.valueOf(e) : e.getMessage());
        }
        return meta;
    }

    /** 专用 skill 执行提示词模板（单 skill 绑定语义）。 */
    String buildSkillPrompt(String subAgentName, String skillName) {
        return "你是" + subAgentName + "领域的 skill 执行智能体，只负责执行 skill「" + skillName + "」。\n"
                + "执行流程（必须严格按顺序逐步执行，禁止在同一轮并行调用多个工具）：\n"
                + "1. 先读取该 skill 的 SKILL.md（skill_tool 或 read_file），理解其分析逻辑、依赖数据范围与输出格式；\n"
                + "2. 读取完成后，再用 get_data_by_topics 获取数据：数据主题清单必须严格采用 SKILL.md"
                + "「依赖数据范围」章节声明的 key，禁止在读取 SKILL.md 之前凭工具描述猜测主题，"
                + "禁止自行扩大主题范围；\n"
                + "3. 若发现 skill 声明的数据主题尚未获取，必须补充调用 get_data_by_topics 获取，"
                + "禁止用其他主题的数据替代 skill 声明主题进行计算；\n"
                + "4. 严格按 skill 要求输出 JSON：{\"skill_name\":\"" + skillName + "\",\"conclusion\":...,"
                + "\"dimensions\":[{\"name\":...,\"status\":PASS/WARN/FAIL,\"detail\":...}],"
                + "\"analysis_conclusion\":...,\"risk_hints\":[...]}。\n"
                + "只输出 JSON，不要输出分析过程或多余解释。";
    }

    String buildQuery(String skillName, String approvalNo, String task) {
        return "审批单号：" + approvalNo + "。调查任务：" + (task == null || task.isBlank() ? "全量调查" : task)
                + "。请执行 skill「" + skillName + "」：先读取 SKILL.md，再严格按其「依赖数据范围」声明的主题"
                + "用 get_data_by_topics 取数，最后只输出该 skill 要求的 JSON 结果。";
    }
}
