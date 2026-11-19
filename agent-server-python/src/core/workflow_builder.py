from __future__ import annotations

from openjiuwen.core.workflow import End, Start, Workflow, WorkflowCard

from src.config import Settings
from src.core.components import AggregatorComponent, DataPrefetchComponent, SubAgentComponent
from src.core.sub_agent_factory import build_sub_agent, sub_agent_keys

WF_ID = "survey"
WF_NAME = "贷前调查"
WF_VERSION = "1.0"


async def build_survey_workflow(settings: Settings | None = None) -> Workflow:
    """构建贷前调查 fork-join 工作流。

    拓扑：Start → DataPrefetch → fork(4 子智能体) → Aggregator(wait_for_all) → End
    - 子智能体节点内按 task 关键词跳过（不命中零 token）
    - 结果经 shared dict 聚合（fork-join 多上游 inputs_schema 不可靠，用 shared dict）
    """
    wf = Workflow(card=WorkflowCard(id=WF_ID, name=WF_NAME, version=WF_VERSION))

    wf.set_start_comp(
        "start", Start(),
        inputs_schema={"approvalNo": "${approvalNo}", "task": "${task}"},
    )
    wf.add_workflow_comp(
        "prefetch", DataPrefetchComponent(),
        inputs_schema={"approvalNo": "${approvalNo}", "task": "${task}"},
    )

    shared: dict = {}
    keys = sub_agent_keys()
    for key in keys:
        agent, cfg = await build_sub_agent(key, settings)
        comp = SubAgentComponent(
            agent=agent,
            name=cfg.get("name", key),
            keywords=cfg.get("keywords", []),
            skill_names=cfg.get("skills", []),
            shared=shared,
            key=key,
        )
        wf.add_workflow_comp(
            key, comp,
            inputs_schema={"approvalNo": "${approvalNo}", "task": "${task}"},
        )

    wf.add_workflow_comp(
        "aggregator", AggregatorComponent(shared=shared, keys=keys),
        wait_for_all=True,
        inputs_schema={"approvalNo": "${approvalNo}"},
    )

    wf.set_end_comp(
        "end", End(),
        inputs_schema={
            "approvalNo": "${approvalNo}",
            "sub_agents": "${aggregator.sub_agents}",
            "summary": "${aggregator.summary}",
        },
    )

    wf.add_connection("start", "prefetch")
    for key in keys:
        wf.add_connection("prefetch", key)
        wf.add_connection(key, "aggregator")
    wf.add_connection("aggregator", "end")
    return wf
