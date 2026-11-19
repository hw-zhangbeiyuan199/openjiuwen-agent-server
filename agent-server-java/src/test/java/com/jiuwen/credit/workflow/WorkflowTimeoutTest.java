package com.jiuwen.credit.workflow;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.session.WorkflowSession;
import com.openjiuwen.core.session.constants.SessionConstants;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.core.workflow.WorkflowSessions;
import com.openjiuwen.core.workflow.component.End;
import com.openjiuwen.core.workflow.component.Start;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 框架工作流超时机制回归测试（无 LLM 依赖）：
 * 框架 Config 内置 WORKFLOW_EXECUTE_TIMEOUT=60s，必须通过 WorkflowSession envs
 * 注入 _execute_timeout 覆盖，否则全量调查会被 60s 掐断。
 */
@SpringBootTest
@ActiveProfiles("test")
class WorkflowTimeoutTest {

    /** 睡 2 秒的组件。 */
    static class SleepComponent extends WorkflowComponent<Object, Object> {
        @Override
        public Object invoke(Object inputs, BaseSession session, ModelContext context) {
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
            return Map.of("done", true);
        }
    }

    private Workflow sleepWorkflow() {
        Workflow wf = new Workflow(WorkflowCard.builder()
                .id("sleep-wf").name("sleep-wf").version("1.0").build());
        wf.setStartComp("start", new Start(), Map.of("v", "${v}"), null);
        wf.addWorkflowComp("sleep", new SleepComponent(), null, null);
        wf.setEndComp("end", new End(), null, null);
        wf.addConnection("start", "sleep");
        wf.addConnection("sleep", "end");
        return wf;
    }

    @Test
    void shortTimeoutShouldTriggerFrameworkExecutionTimeout() {
        WorkflowSession session = WorkflowSessions.createWorkflowSession(null, "timeout-t1",
                Map.of(SessionConstants.WORKFLOW_EXECUTE_TIMEOUT, 1.0));
        assertThatThrownBy(() -> Runner.runWorkflow(sleepWorkflow(), Map.of("v", 1), session)
                        .toCompletableFuture().get(10, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("time limit");
    }

    @Test
    void sufficientTimeoutShouldComplete() throws Exception {
        WorkflowSession session = WorkflowSessions.createWorkflowSession(null, "timeout-t2",
                Map.of(SessionConstants.WORKFLOW_EXECUTE_TIMEOUT, 5.0));
        Object output = Runner.runWorkflow(sleepWorkflow(), Map.of("v", 1), session)
                .toCompletableFuture().get(20, TimeUnit.SECONDS);
        assertThat(output).isNotNull();
    }
}
