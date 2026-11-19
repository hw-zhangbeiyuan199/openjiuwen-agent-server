package com.jiuwen.credit.dto;

/**
 * 贷前调查响应（对齐 Python 版 SurveyResult）。
 */
public record SurveyResponse(String approvalNo, Object output) {
}
