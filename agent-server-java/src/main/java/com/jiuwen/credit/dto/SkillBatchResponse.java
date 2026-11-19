package com.jiuwen.credit.dto;

/**
 * 指定 skill 列表批量并行执行响应（output 含 skills 明细/summary/elapsed_ms，
 * 无效 skill 以 status=not_found 条目返回）。
 */
public record SkillBatchResponse(String approvalNo, Object output) {
}
