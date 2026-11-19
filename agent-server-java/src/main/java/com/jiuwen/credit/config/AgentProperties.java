package com.jiuwen.credit.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 智能体运行配置。
 */
@Data
@ConfigurationProperties(prefix = "agent")
public class AgentProperties {

    /** ReActAgent 最大迭代轮数（对齐 Python AGENT_MAX_ITERATIONS） */
    private int maxIterations = 25;

    /** 本地 SysOperation id（read_file/execute_code/execute_cmd 工具来源） */
    private String sysOperationId = "credit_sys_op";

    /** 工作流整体执行超时（秒，对齐 Python WORKFLOW_EXECUTE_TIMEOUT） */
    private double workflowExecuteTimeout = 300.0;

    /** 按 skill 并行执行接口（每个 skill 绑定一个 ReActAgent，线程池并行） */
    private SkillExecutor skillExecutor = new SkillExecutor();

    /** 指定 skill 列表批量并行执行接口（每请求为每个 skill 新建 ReActAgent，通用 system 模板） */
    private SkillBatch skillBatch = new SkillBatch();

    @Data
    public static class SkillExecutor {

        /** 并行执行线程池大小（默认 50，可配置） */
        private int poolSize = 50;

        /** 整体执行超时（秒），超时返回 504 */
        private double executeTimeout = 300.0;
    }

    @Data
    public static class SkillBatch {

        /** 并发线程数（默认 10，可配置） */
        private int poolSize = 10;

        /** 整体执行超时（秒），超时返回 504 */
        private double executeTimeout = 300.0;
    }
}
