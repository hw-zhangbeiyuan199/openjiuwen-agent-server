package com.jiuwen.credit.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * 按 skill 并行执行请求。
 */
public record SkillExecuteRequest(
        @NotBlank(message = "approvalNo 不能为空")
        String approvalNo,
        String task) {
}
