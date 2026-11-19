package com.jiuwen.credit.config;

import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.core.runner.Runner;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * openjiuwen Runner 全局生命周期管理。
 *
 * <p>SmartLifecycle#start 在全部 Bean 初始化完成后、开始对外提供 HTTP 服务前执行；
 * SysOperation/工具/agent 的注册必须发生在 Runner.start() 之后（Python 版实测陷阱）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RunnerLifecycle implements SmartLifecycle {

    private volatile boolean running = false;

    @Override
    public void start() {
        // 注册内置模型客户端工厂（含 AgentHint 所需的 AscendAffinity provider）
        DefaultModelClientFactories.ensureRegistered();
        Runner.start().toCompletableFuture().join();
        running = true;
        log.info("openjiuwen Runner started");
    }

    @Override
    public void stop() {
        if (running) {
            running = false;
            try {
                Runner.stop().toCompletableFuture().join();
                log.info("openjiuwen Runner stopped");
            } catch (Exception e) {
                log.warn("Runner stop error: {}", e.getMessage());
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        // 尽量靠后启动、靠前停止
        return Integer.MAX_VALUE;
    }
}
