from __future__ import annotations

import asyncio
from typing import Any

from src.config import Settings, get_settings
from src.core.agent_builder import build_react_agent
from src.core.json_extractor import extract_json_node
from src.core.review_config import (
    get_review_system_prompt,
    resolve_risk_ids_to_skills,
    get_skill_data_topics,
)
from src.schemas.dto import ReviewResult
from src.tools.credit_data import reset_current_approval_no, set_current_approval_no


class ReviewService:
    """审查审批应用服务：按 riskIds 经 N:1 映射解析为 skill 清单，并发执行后汇总。

    - riskIds → skills（去重，同一 skill 只执行一次）
    - 每 skill 一个独立 ReActAgent，asyncio.gather 并发
    - contextvars 按 Task 隔离 approvalNo
    - query 中带命中的 riskId，让 LLM 聚焦审查
    """

    async def execute(self, approval_no: str, risk_ids: list[str]) -> ReviewResult:
        s = get_settings()
        if not s.has_llm:
            raise ValueError(
                "LLM_API_KEY 未配置，请在 .env 中填写 LLM_API_KEY/LLM_BASE_URL/LLM_MODEL_NAME"
            )
        skill_map = resolve_risk_ids_to_skills(risk_ids)
        if not skill_map:
            raise ValueError(
                f"riskIds {risk_ids} 均未匹配到 skill，请检查 review-skills.yml 映射"
            )
        tasks = [
            self._execute_skill(name, hit_rids, approval_no, s)
            for name, hit_rids in skill_map.items()
        ]
        results = await asyncio.gather(*tasks)
        overall = self._aggregate(results, approval_no)
        return ReviewResult(approval_no=approval_no, output=overall)

    async def _execute_skill(
        self,
        skill_name: str,
        hit_risk_ids: list[str],
        approval_no: str,
        settings: Settings,
    ) -> dict[str, Any]:
        token = set_current_approval_no(approval_no)
        try:
            agent = await build_react_agent(
                agent_id=f"review-{skill_name}",
                agent_name=skill_name,
                description=f"审查skill: {skill_name}",
                system_prompt=get_review_system_prompt(),
                skill_names=[skill_name],
                settings=settings,
                parallel_tool_calls=True,
            )
            data_topics = get_skill_data_topics(skill_name)
            query = (
                f"审批单号：{approval_no}。"
                f"需审查的 skill：{skill_name}。"
                f"本次命中的风险点(riskId)：{hit_risk_ids}。"
                f"请先 read_file 读取该 skill 的 skill.md 了解各 riskId 审查标准，"
                f"再用 get_data_by_topics 获取数据主题 {data_topics}，"
                f"逐一审查命中的 riskId，最后输出 JSON。"
            )
            result = await agent.invoke({"query": query, "conversation_id": approval_no})
        finally:
            reset_current_approval_no(token)

        output = result.get("output", "") if isinstance(result, dict) else str(result)
        parsed = extract_json_node(output)
        return {
            "skill_name": skill_name,
            "hit_risk_ids": hit_risk_ids,
            "status": "completed",
            "result": parsed if parsed is not None else output,
        }

    @staticmethod
    def _aggregate(results: list[dict], approval_no: str) -> dict[str, Any]:
        skills: list[dict] = []
        has_rejected = False
        has_need_review = False
        checked_total = 0
        for r in results:
            skills.append(r)
            res = r.get("result")
            if not isinstance(res, dict):
                continue
            for rr in res.get("risk_results", []):
                checked_total += 1
                c = rr.get("conclusion")
                if c == "REJECTED":
                    has_rejected = True
                elif c == "NEED_REVIEW":
                    has_need_review = True
        if has_rejected:
            overall = "REJECTED"
        elif has_need_review:
            overall = "NEED_REVIEW"
        else:
            overall = "APPROVED"
        summary = (
            f"共审查 {len(results)} 个 skill、{checked_total} 个风险点，"
            f"整体结论：{overall}"
        )
        return {
            "approvalNo": approval_no,
            "overall_conclusion": overall,
            "skills": skills,
            "summary": summary,
        }
