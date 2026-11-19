package com.jiuwen.credit.service;

import com.jiuwen.credit.config.AgentProperties;
import com.jiuwen.credit.config.LlmProperties;
import com.jiuwen.credit.core.AgentBuilderFactory;
import com.jiuwen.credit.core.SubAgentConfig;
import com.jiuwen.credit.core.SubAgentConfigLoader;
import com.jiuwen.credit.dto.SurveyResponse;
import com.jiuwen.credit.workflow.SurveyWorkflowBuilder;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.WorkflowSession;
import com.openjiuwen.core.session.constants.SessionConstants;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.WorkflowSessions;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 贷前调查应用服务：管理子智能体单例，构建并运行 fork-join 工作流，返回汇聚结果
 * （对齐 Python 版 SurveyService）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SurveyService {

    private final AgentBuilderFactory agentBuilderFactory;
    private final SubAgentConfigLoader subAgentConfigLoader;
    private final SurveyWorkflowBuilder surveyWorkflowBuilder;
    private final LlmProperties llmProperties;
    private final AgentProperties agentProperties;

    private volatile Map<String, ReActAgent> agents;

    /**
     * 获取（惰性构建）4 个子智能体单例。构建不调用 LLM（渐进式 skill 仅加载元数据），
     * 冒烟测试可直接调用本方法验证构建链路。
     */
    public Map<String, ReActAgent> getOrBuildAgents() {
        Map<String, ReActAgent> result = this.agents;
        if (result == null) {
            synchronized (this) {
                if (this.agents == null) {
                    Map<String, SubAgentConfig> configs = subAgentConfigLoader.load();
                    Map<String, ReActAgent> built = new LinkedHashMap<>();
                    for (Map.Entry<String, SubAgentConfig> entry : configs.entrySet()) {
                        SubAgentConfig cfg = entry.getValue();
                        built.put(entry.getKey(), agentBuilderFactory.build(
                                "survey-" + entry.getKey(),
                                cfg.getName(),
                                cfg.getDescription(),
                                cfg.getSystemPrompt(),
                                cfg.getSkills()));
                    }
                    log.info("贷前调查子智能体构建完成: {}", built.keySet());
                    this.agents = built;
                }
                result = this.agents;
            }
        }
        return result;
    }

    public SurveyResponse execute(String approvalNo, String task) {
        if (!llmProperties.hasLlm()) {
            throw new IllegalArgumentException(
                    "LLM 未配置，请设置 llm.api-key / llm.api-base / llm.model-name（或环境变量 LLM_API_KEY/LLM_API_BASE/LLM_MODEL_NAME）");
        }
        Map<String, ReActAgent> agents = getOrBuildAgents();
        Workflow workflow = surveyWorkflowBuilder.build(agents);

        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("approvalNo", approvalNo);
        inputs.put("task", task == null ? "" : task);

        long timeoutSeconds = (long) Math.max(1, agentProperties.getWorkflowExecuteTimeout());
        // 框架 Workflow 内置执行超时为 60s（Config builtin）。
        // 必须把 agent.workflow-execute-timeout 通过 session envs 注入 _execute_timeout
        // 覆盖之（等价于 Python 版 os.environ.setdefault("WORKFLOW_EXECUTE_TIMEOUT", ...)），
        // 否则全量调查必然在 60s 处被 WORKFLOW_EXECUTION_TIMEOUT 掐断。
        WorkflowSession workflowSession = WorkflowSessions.createWorkflowSession(null, approvalNo,
                Map.of(SessionConstants.WORKFLOW_EXECUTE_TIMEOUT, (double) timeoutSeconds));
        Object raw;
        try {
            raw = Runner.runWorkflow(workflow, inputs, workflowSession)
                    .toCompletableFuture()
                    // 服务层留 15s 缓冲：让框架先报出带细节的 WORKFLOW_EXECUTION_TIMEOUT
                    .get(timeoutSeconds + 15, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new SurveyTimeoutException("贷前调查工作流执行超时（>" + timeoutSeconds + "s），approvalNo=" + approvalNo);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SurveyExecutionException("工作流执行被中断", e);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new SurveyExecutionException("调查执行失败: " + cause.getMessage(), cause);
        }

        Object data = raw;
        if (raw instanceof WorkflowOutput workflowOutput) {
            if (WorkflowExecutionState.ERROR.equals(workflowOutput.getState())) {
                throw new SurveyExecutionException("调查工作流执行出错: " + workflowOutput.getResult());
            }
            data = workflowOutput.getResult();
        }
        if (data instanceof Map<?, ?> map && map.get("output") instanceof Map<?, ?> outputMap) {
            data = outputMap;
        }
        if (!(data instanceof Map)) {
            data = Map.of("output", data);
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> output = new LinkedHashMap<>((Map<String, Object>) data);
        output.putIfAbsent("approvalNo", approvalNo);
        return new SurveyResponse(approvalNo, output);
    }
}
