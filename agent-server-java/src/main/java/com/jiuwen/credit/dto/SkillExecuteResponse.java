package com.jiuwen.credit.dto;

/**
 * 按 skill 并行执行响应（output 含 skills 明细/summary/elapsed_ms）。
 */
public record SkillExecuteResponse(String approvalNo, Object output) {
}
