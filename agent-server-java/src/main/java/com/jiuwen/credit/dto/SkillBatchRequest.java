package com.jiuwen.credit.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;

import java.util.List;

/**
 * 指定 skill 列表批量并行执行请求。
 */
public record SkillBatchRequest(
        @NotBlank(message = "approvalNo 不能为空")
        String approvalNo,
        String task,
        @NotEmpty(message = "skills 不能为空")
        List<String> skills) {
}
