package com.jiuwen.credit.workflow;

import com.jiuwen.credit.core.SubAgentConfig;
import com.jiuwen.credit.core.SubAgentConfigLoader;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.component.End;
import com.openjiuwen.core.workflow.component.Start;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 贷前调查 fork-join 工作流构建器（对齐 Python 版 workflow_builder）。
 *
 * <p>拓扑：Start → DataPrefetch → fork(4 子智能体) → Aggregator(wait_for_all) → End。</p>
 *
 * <p><b>并发设计</b>：4 个 ReActAgent 为应用级单例（构建成本高：skill 注册），
 * Workflow 每次请求新建（构建廉价），shared 聚合 map 为请求级 ConcurrentHashMap，
 * 天然隔离并发请求。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SurveyWorkflowBuilder {

    public static final String WF_ID = "survey";
    public static final String WF_NAME = "贷前调查";
    public static final String WF_VERSION = "1.0";

    private final SubAgentConfigLoader subAgentConfigLoader;

    /**
     * 构建一次执行用的 fork-join 工作流。
     *
     * @param agents 子智能体单例（key 与 sub-agents.yml 一致）
     */
    public Workflow build(Map<String, ReActAgent> agents) {
        Map<String, SubAgentConfig> configs = subAgentConfigLoader.load();
        Map<String, Object> shared = new ConcurrentHashMap<>();

        Workflow workflow = new Workflow(WorkflowCard.builder()
                .id(WF_ID).name(WF_NAME).version(WF_VERSION)
                .description("贷前调查 fork-join 工作流：数据预取 → 4 子智能体并行调查 → 汇聚")
                .build());

        workflow.setStartComp("start", new Start(),
                Map.of("approvalNo", "${approvalNo}", "task", "${task}"), null);

        workflow.addWorkflowComp("prefetch", new DataPrefetchComponent(),
                Map.of("approvalNo", "${start.approvalNo}", "task", "${start.task}"), null);

        List<String> keys = List.copyOf(configs.keySet());
        for (String key : keys) {
            SubAgentConfig cfg = configs.get(key);
            ReActAgent agent = agents.get(key);
            if (agent == null) {
                throw new IllegalStateException("子智能体未构建: " + key);
            }
            workflow.addWorkflowComp(key,
                    new SubAgentComponent(agent, cfg.getName(), cfg.getKeywords(), cfg.getSkills(), shared, key),
                    Map.of("approvalNo", "${start.approvalNo}", "task", "${start.task}"),
                    null);
        }

        // 汇聚节点：wait_for_all=true（barrier，全部前驱完成才执行一次）
        workflow.addWorkflowComp("aggregator",
                new AggregatorComponent(shared, keys),
                true,
                Map.of("approvalNo", "${start.approvalNo}"),
                null, null, null, null);

        workflow.setEndComp("end", new End(),
                Map.of(
                        "approvalNo", "${start.approvalNo}",
                        "sub_agents", "${aggregator.sub_agents}",
                        "summary", "${aggregator.summary}"),
                null);

        workflow.addConnection("start", "prefetch");
        for (String key : keys) {
            workflow.addConnection("prefetch", key);
            workflow.addConnection(key, "aggregator");
        }
        workflow.addConnection("aggregator", "end");
        return workflow;
    }
}
