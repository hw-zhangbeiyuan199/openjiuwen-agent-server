from __future__ import annotations

from typing import Any

from openjiuwen.core.graph.executable import Input, Output
from openjiuwen.core.session.node import Session
from openjiuwen.core.workflow import WorkflowComponent

from src.core.json_extractor import extract_json_node
from src.tools.credit_data import reset_current_approval_no, set_current_approval_no


class DataPrefetchComponent(WorkflowComponent):
    """数据预热节点：校验审批单号、按需预热信贷数据。

    mock 数据由 get_data_by_topics 按需读取，这里仅做校验与透传。
    """

    async def invoke(self, inputs: Input, session: Session, context) -> Output:
        approval_no = (inputs or {}).get("approvalNo", "")
        task = (inputs or {}).get("task", "")
        if not approval_no:
            return {"approvalNo": "", "task": task, "warning": "approvalNo 为空"}
        return {"approvalNo": approval_no, "task": task}


class SubAgentComponent(WorkflowComponent):
    """子智能体节点：按 task 关键词路由，命中则运行 ReActAgent 执行其 skills。

    - 不命中关键词：返回 skipped，不调 LLM（零 token）
    - 命中：本 task set approvalNo contextvar，invoke agent，结果写 shared[key]
    """

    def __init__(self, agent, name: str, keywords: list[str], skill_names: list[str],
                 shared: dict, key: str) -> None:
        self.agent = agent
        self.name = name
        self.keywords = keywords or []
        self.skill_names = skill_names or []
        self.shared = shared
        self.key = key

    def task_matches(self, task: str) -> bool:
        if not task:
            return True
        if not self.keywords:
            return True
        return any(kw in task for kw in self.keywords)

    async def invoke(self, inputs: Input, session: Session, context) -> Output:
        approval_no = (inputs or {}).get("approvalNo", "")
        task = (inputs or {}).get("task", "")

        if not self.task_matches(task):
            meta = {
                "sub_agent": self.name,
                "status": "skipped",
                "reason": f"task={task!r} 未命中关键词 {self.keywords}",
                "skills": [{"skill_name": sn, "status": "skipped"} for sn in self.skill_names],
            }
            self.shared[self.key] = meta
            return meta

        token = set_current_approval_no(approval_no)
        try:
            query = (
                f"审批单号：{approval_no}。调查任务：{task or '全量调查'}。"
                f"请按顺序执行全部 skill，每个 skill 用 get_data_by_topics 获取所需数据，"
                f"最后输出 JSON 汇总：{{\"sub_agent\":\"{self.name}\","
                f"\"skills\":[{{\"skill_name\":...,\"result\":...}}],\"summary\":...}}。"
            )
            result = await self.agent.invoke({"query": query, "conversation_id": approval_no})
        finally:
            reset_current_approval_no(token)

        output = result.get("output", "") if isinstance(result, dict) else str(result)
        parsed = extract_json_node(output)
        meta = {
            "sub_agent": self.name,
            "status": "completed",
            "skills": [{"skill_name": sn, "status": "executed"} for sn in self.skill_names],
            "result": parsed if parsed is not None else output,
            "summary": (parsed.get("summary") if isinstance(parsed, dict) else None),
        }
        self.shared[self.key] = meta
        return meta


class AggregatorComponent(WorkflowComponent):
    """汇聚节点：等待全部子智能体完成后，从 shared dict 聚合 L2 结果。"""

    def __init__(self, shared: dict, keys: list[str]) -> None:
        self.shared = shared
        self.keys = keys

    async def invoke(self, inputs: Input, session: Session, context) -> Output:
        sub_agents = []
        for k in self.keys:
            meta = self.shared.get(k)
            if meta is None:
                sub_agents.append({"sub_agent": k, "status": "missing"})
            else:
                sub_agents.append(meta)
        completed = [m for m in sub_agents if m.get("status") == "completed"]
        skipped = [m for m in sub_agents if m.get("status") == "skipped"]
        summary = (
            f"共 {len(sub_agents)} 个子智能体：{len(completed)} 完成，"
            f"{len(skipped)} 跳过"
        )
        return {"sub_agents": sub_agents, "summary": summary}
