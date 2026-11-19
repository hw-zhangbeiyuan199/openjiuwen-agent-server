package com.jiuwen.credit.web;

import com.jiuwen.credit.dto.SkillBatchRequest;
import com.jiuwen.credit.dto.SkillBatchResponse;
import com.jiuwen.credit.service.SkillBatchService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 指定 skill 列表批量并行执行接口：输入业务 id 与 skill 名称列表，
 * 后台为每个 skill 新建一个 ReActAgent（通用 system 模板），线程池并发执行
 * （默认 10），全部完成后收集结果汇总返回；无效 skill 跳过（not_found）。
 */
@RestController
@RequestMapping("/api/agents/survey/skills")
@RequiredArgsConstructor
public class SkillBatchController {

    private final SkillBatchService skillBatchService;

    @PostMapping("/batch/execute")
    public SkillBatchResponse execute(@Valid @RequestBody SkillBatchRequest request) {
        return skillBatchService.execute(request.approvalNo(), request.task(), request.skills());
    }
}
