package com.jiuwen.credit.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * 贷前调查请求（对齐 Python 版 SurveyRequest）。
 */
public record SurveyRequest(
        @NotBlank(message = "approvalNo 不能为空")
        String approvalNo,
        String task) {
}
