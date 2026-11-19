package com.jiuwen.credit.web;

import com.jiuwen.credit.dto.SkillExecuteRequest;
import com.jiuwen.credit.dto.SkillExecuteResponse;
import com.jiuwen.credit.service.SkillExecutorService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 按 skill 并行执行接口：每个 skill 绑定一个 ReActAgent，线程池并行执行全部
 * skill agent（无关键词过滤），收集结果并汇总。
 */
@RestController
@RequestMapping("/api/agents/survey/skills")
@RequiredArgsConstructor
public class SkillExecuteController {

    private final SkillExecutorService skillExecutorService;

    @PostMapping("/execute")
    public SkillExecuteResponse execute(@Valid @RequestBody SkillExecuteRequest request) {
        return skillExecutorService.execute(request.approvalNo(), request.task());
    }
}
