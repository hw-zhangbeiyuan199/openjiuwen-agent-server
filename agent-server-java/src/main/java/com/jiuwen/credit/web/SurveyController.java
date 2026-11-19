package com.jiuwen.credit.web;

import com.jiuwen.credit.dto.SurveyRequest;
import com.jiuwen.credit.dto.SurveyResponse;
import com.jiuwen.credit.service.SurveyService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 贷前调查接口（对齐 Python 版 POST /api/agents/survey/execute）。
 */
@RestController
@RequestMapping("/api/agents/survey")
@RequiredArgsConstructor
public class SurveyController {

    private final SurveyService surveyService;

    /**
     * 执行贷前调查。根据 task 动态路由到对应子智能体，返回汇聚后的调查结果。
     */
    @PostMapping("/execute")
    public SurveyResponse execute(@Valid @RequestBody SurveyRequest request) {
        return surveyService.execute(request.approvalNo(), request.task());
    }
}
