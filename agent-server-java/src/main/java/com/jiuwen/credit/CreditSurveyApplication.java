package com.jiuwen.credit;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * 贷前调查分析智能体服务入口。
 *
 * <p>基于 openjiuwen agent-core-java 框架，复刻 Python 版 agent-server-jiuwen 的
 * 贷前调查智能体：Workflow fork-join 主从架构（4 个子 ReActAgent 并行执行各自 skill）。</p>
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class CreditSurveyApplication {

    public static void main(String[] args) {
        System.setProperty("file.encoding", "UTF-8");
        SpringApplication.run(CreditSurveyApplication.class, args);
    }
}
