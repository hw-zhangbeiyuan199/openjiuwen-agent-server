package com.jiuwen.credit.service;

import com.jiuwen.credit.config.AgentProperties;
import com.jiuwen.credit.config.LlmProperties;
import com.jiuwen.credit.core.AgentBuilderFactory;
import com.jiuwen.credit.core.AgentResults;
import com.jiuwen.credit.core.AgentSessions;
import com.jiuwen.credit.core.JsonExtractor;
import com.jiuwen.credit.dto.SkillBatchResponse;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * “指定 skill 列表批量并行执行”服务：调用方给出业务 id 与 skill 名称列表，
 * 后台为每个 skill 新建一个 ReActAgent（同一份通用 system 模板），线程池并发执行
 * （默认 10，{@code agent.skill-batch.pool-size} 可配），全部完成后收集结果汇总返回。
 *
 * <ul>
 *   <li>无效 skill 名跳过（status=not_found，附可用清单），不影响其他 skill</li>
 *   <li>每请求新建 agent（构建在线程池任务内进行，构建本身也并行化）</li>
 *   <li>sessionId = approvalNo（get_data_by_topics 取数路由）；agent_hint.session_id
 *       经 AgentSessions env 注入为每次会话唯一 UUID</li>
 *   <li>agent 以流式（stream）模式执行：底层 LLM 调用为 token 级流式（网关不支持时
 *       框架自动回退非流式），增量 chunk 服务端消费后丢弃，取末尾结果聚合——
 *       对外 JSON 契约不变；流式异常（如网关瞬时流连接取消）自动降级非流式
 *       invoke 重试一次</li>
 *   <li>全局 AgentHint / Langfuse 遥测经 AgentBuilderFactory 统一构建链自动生效</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SkillBatchService {

    /** 通用 system 模板：所有 skill 的 ReActAgent 完全相同（skill 身份由 query 与注册元数据承载）。 */
    public static final String COMMON_SYSTEM_PROMPT = "你是 skill 执行智能体，负责执行指定的一项 skill。\n"
            + "执行流程（必须严格按顺序逐步执行，禁止在同一轮并行调用多个工具）：\n"
            + "1. 先读取该 skill 的 SKILL.md（skill_tool 或 read_file），理解其分析逻辑、依赖数据范围与输出格式；\n"
            + "2. 读取完成后，再用 get_data_by_topics 获取数据：数据主题清单必须严格采用 SKILL.md"
            + "「依赖数据范围」章节声明的 key，禁止在读取 SKILL.md 之前凭工具描述猜测主题，"
            + "禁止自行扩大主题范围；\n"
            + "3. 若发现 skill 声明的数据主题尚未获取，必须补充调用 get_data_by_topics 获取，"
            + "禁止用其他主题的数据替代 skill 声明主题进行计算；\n"
            + "4. 严格按 skill 要求输出 JSON：{\"skill_name\":...,\"conclusion\":...,"
            + "\"dimensions\":[{\"name\":...,\"status\":PASS/WARN/FAIL,\"detail\":...}],"
            + "\"analysis_conclusion\":...,\"risk_hints\":[...]}。\n"
            + "只输出 JSON，不要输出分析过程或多余解释。";

    private final AgentBuilderFactory agentBuilderFactory;
    private final LlmProperties llmProperties;
    private final AgentProperties agentProperties;

    private ThreadPoolTaskExecutor executor;

    @PostConstruct
    void initPool() {
        int size = Math.max(1, agentProperties.getSkillBatch().getPoolSize());
        ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor();
        pool.setCorePoolSize(size);
        pool.setMaxPoolSize(size);
        pool.setQueueCapacity(100);
        pool.setThreadNamePrefix("skill-batch-");
        pool.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        pool.setWaitForTasksToCompleteOnShutdown(false);
        pool.setAwaitTerminationSeconds(5);
        pool.initialize();
        this.executor = pool;
        log.info("skill 批量并行执行线程池已初始化: size={}", size);
    }

    @PreDestroy
    void shutdownPool() {
        if (executor != null) {
            executor.shutdown();
            log.info("skill 批量并行执行线程池已关闭");
        }
    }

    public SkillBatchResponse execute(String approvalNo, String task, List<String> skills) {
        if (!llmProperties.hasLlm()) {
            throw new IllegalArgumentException(
                    "LLM 未配置，请设置 llm.api-key / llm.api-base / llm.model-name（或环境变量 LLM_API_KEY/LLM_API_BASE/LLM_MODEL_NAME）");
        }
        List<String> requested = normalize(skills);
        Map<String, Object> output = executeAll(approvalNo, task, requested);
        return new SkillBatchResponse(approvalNo, output);
    }

    private static List<String> normalize(List<String> skills) {
        if (skills == null) {
            throw new IllegalArgumentException("skills 不能为空");
        }
        List<String> requested = skills.stream()
                .filter(s -> s != null && !s.isBlank())
                .distinct()
                .toList();
        if (requested.isEmpty()) {
            throw new IllegalArgumentException("skills 不能为空");
        }
        return requested;
    }

    /** 有效/无效 skill 拆分（包可见，便于单测）。 */
    record SkillPartition(List<String> valid, Map<String, String> notFound) {
    }

    SkillPartition partition(List<String> skills) {
        List<String> valid = new ArrayList<>();
        Map<String, String> notFound = new LinkedHashMap<>();
        List<String> available = agentBuilderFactory.listAvailableSkillNames();
        for (String skill : skills) {
            if (agentBuilderFactory.findSkillDir(skill) != null) {
                valid.add(skill);
            } else {
                notFound.put(skill, "未找到 skill 目录（可用 skill：" + String.join("、", available) + "）");
            }
        }
        return new SkillPartition(valid, notFound);
    }

    /** 全部选中 skill 提交线程池并行执行，deadline 汇聚，按请求顺序聚合输出（包可见，便于单测）。 */
    Map<String, Object> executeAll(String approvalNo, String task, List<String> skills) {
        long start = System.currentTimeMillis();
        long timeoutSeconds = (long) Math.max(1, agentProperties.getSkillBatch().getExecuteTimeout());

        SkillPartition partition = partition(skills);
        Map<String, Future<Map<String, Object>>> futures = new LinkedHashMap<>();
        for (String skill : partition.valid()) {
            futures.put(skill, executor.submit(() -> invokeSkill(skill, approvalNo, task)));
        }

        Map<String, Map<String, Object>> executed = new LinkedHashMap<>();
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        try {
            for (Map.Entry<String, Future<Map<String, Object>>> entry : futures.entrySet()) {
                long remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0) {
                    throw new java.util.concurrent.TimeoutException();
                }
                executed.put(entry.getKey(), entry.getValue().get(remaining, TimeUnit.NANOSECONDS));
            }
        } catch (java.util.concurrent.TimeoutException e) {
            futures.values().forEach(f -> f.cancel(true));
            throw new SurveyTimeoutException(
                    "skill 批量执行超时（>" + timeoutSeconds + "s），approvalNo=" + approvalNo);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            futures.values().forEach(f -> f.cancel(true));
            throw new SurveyExecutionException("skill 批量执行被中断", e);
        } catch (ExecutionException e) {
            futures.values().forEach(f -> f.cancel(true));
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new SurveyExecutionException("skill 批量执行失败: " + cause.getMessage(), cause);
        }

        // 按请求顺序组装：not_found 条目 + 执行结果
        List<Map<String, Object>> results = new ArrayList<>();
        long completed = 0;
        long failed = 0;
        long notFoundCount = 0;
        for (String skill : skills) {
            if (partition.notFound().containsKey(skill)) {
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("skill_name", skill);
                meta.put("status", "not_found");
                meta.put("reason", partition.notFound().get(skill));
                results.add(meta);
                notFoundCount++;
                continue;
            }
            Map<String, Object> meta = executed.get(skill);
            results.add(meta);
            if (meta != null && "completed".equals(meta.get("status"))) {
                completed++;
            } else {
                failed++;
            }
        }

        StringBuilder summary = new StringBuilder()
                .append("共 ").append(results.size()).append(" 个 skill：")
                .append(completed).append(" 完成，").append(failed).append(" 失败");
        if (notFoundCount > 0) {
            summary.append("，").append(notFoundCount).append(" 未找到");
        }

        Map<String, Object> output = new LinkedHashMap<>();
        output.put("approvalNo", approvalNo);
        output.put("skills", results);
        output.put("summary", summary.toString());
        output.put("elapsed_ms", System.currentTimeMillis() - start);
        return output;
    }

    /** 单个 skill 执行（线程池内运行）：每请求新建 agent，异常隔离为 error meta。 */
    private Map<String, Object> invokeSkill(String skill, String approvalNo, String task) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("skill_name", skill);
        try {
            ReActAgent agent = buildSkillAgent(skill);
            return runAgent(agent, skill, approvalNo, task, meta);
        } catch (Exception e) {
            log.error("skill {} 执行异常（approvalNo={}）", skill, approvalNo, e);
            meta.put("status", "error");
            meta.put("reason", e.getMessage() == null ? String.valueOf(e) : e.getMessage());
            return meta;
        }
    }

    /** 每请求新建 skill agent。通用 system 模板 + 单 skill 注册（经 AgentBuilderFactory 统一构建链）。 */
    public ReActAgent buildSkillAgent(String skill) {
        return agentBuilderFactory.build(
                "survey-batch-" + skill,
                skill + " 执行智能体",
                "批量执行 skill: " + skill,
                COMMON_SYSTEM_PROMPT,
                List.of(skill));
    }

    /** agent 调用与结果解析（包可见，便于测试注入 stub agent）。流式优先，流式异常自动降级非流式 invoke。 */
    Map<String, Object> runAgent(ReActAgent agent, String skill, String approvalNo, String task,
                                 Map<String, Object> meta) throws Exception {
        String query = buildQuery(skill, approvalNo, task);
        Map<String, Object> agentInputs = new LinkedHashMap<>();
        agentInputs.put("query", query);
        agentInputs.put("conversation_id", approvalNo);

        Object result;
        // AgentHint 开启时会话携带 KVCacheRuntime：模型调用租约生效，结束统一释放（幂等）
        try (AgentSessions.KvSession kvSession = AgentSessions.create(approvalNo, agent)) {
            try {
                result = consumeStream(agent, agentInputs, kvSession.session());
            } catch (Exception e) {
                // 框架对"流读取取消"类错误中止重试（不触发内部 fallbackToNonStream），
                // 网关瞬时流式抖动会直接失败——此处降级为非流式 invoke 重试一次（新会话；
                // AgentSessions.create 会同时清掉失败流运行残留在 contextPool 的历史，
                // 避免重试请求带上半截对话）。
                log.warn("skill {} 流式执行失败，降级非流式 invoke（approvalNo={}）：{}",
                        skill, approvalNo, e.getMessage());
                try (AgentSessions.KvSession fallback = AgentSessions.create(approvalNo, agent)) {
                    result = agent.invoke(agentInputs, fallback.session());
                }
            }
        }

        String output = AgentResults.extractOutput(result);
        String finishReason = AgentResults.extractString(result, "finish_reason");
        Object parsed = JsonExtractor.extractJsonNode(output);

        meta.put("status", "completed");
        if (AgentResults.isTruncated(finishReason)) {
            meta.put("warning", "LLM 输出被 max_tokens 截断（finish_reason=" + finishReason
                    + "），结果 JSON 可能不完整，请调大 llm.max-tokens");
            log.warn("skill {} 输出被截断（finish_reason={}，approvalNo={}）", skill, finishReason, approvalNo);
        }
        meta.put("result", parsed != null ? parsed : output);
        if (parsed instanceof Map<?, ?> parsedMap) {
            meta.put("summary", parsedMap.get("summary"));
            if (parsedMap.get("risk_hints") != null) {
                meta.put("risk_hints", parsedMap.get("risk_hints"));
            }
        }
        return meta;
    }

    String buildQuery(String skill, String approvalNo, String task) {
        return "审批单号：" + approvalNo + "。随机参数：" + (task == null || task.isBlank() ? "全量调查" : task)
                + "。请执行 skill「" + skill + "」：先读取 SKILL.md，再严格按其「依赖数据范围」声明的主题"
                + "用 get_data_by_topics 取数，最后只输出该 skill 要求的 JSON 结果。";
    }

    /**
     * 流式执行 agent：消费全部增量 chunk（服务端丢弃），返回末尾的结果 Map。
     * 框架将最终结果包装为 {@code OutputSchema("answer", 0, payload)} 写入流末尾，
     * payload 为含 output/result_type/finish_reason 的 Map（与 invoke 返回值同构，
     * 经 AgentResults 解析）——需解包后识别，且保留最后一个匹配（answer 恒为末尾）。
     * 防御回退：迭代器仅产出单个元素且非结果 Map 时直接采用该元素。
     */
    private static Object consumeStream(ReActAgent agent, Map<String, Object> agentInputs,
                                        AgentSession agentSession) {
        Iterator<Object> it = agent.stream(agentInputs, agentSession, List.of(StreamMode.OUTPUT));
        Object finalResult = null;
        Object single = null;
        int count = 0;
        while (it.hasNext()) {
            Object chunk = it.next();
            count++;
            single = chunk;
            Object payload = chunk instanceof OutputSchema schema ? schema.getPayload() : chunk;
            if (payload instanceof Map<?, ?> m && (m.containsKey("output") || m.containsKey("result_type"))) {
                finalResult = payload;
            }
        }
        if (finalResult != null) {
            return finalResult;
        }
        return count == 1 ? single : null;
    }
}
