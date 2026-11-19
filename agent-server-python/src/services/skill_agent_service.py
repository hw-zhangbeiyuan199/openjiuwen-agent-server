from __future__ import annotations

import uuid
from typing import Any

from openjiuwen.core.common.logging import logger
from openjiuwen.core.session.agent import create_agent_session

from src.config import SKILLS_DIR, get_settings
from src.core.agent_builder import build_react_agent, find_skill_dir
from src.core.json_extractor import extract_json_node
from src.core.kv_cache import get_kv_cache_runtime
from src.core.skill_agent_config import (
    get_skill_agent_description,
    get_skill_agent_name,
    get_skill_agent_system_prompt,
)
from src.schemas.dto import SkillAgentResult
from src.tools.credit_data import reset_current_approval_no, set_current_approval_no


def _resolve_skill_names(skills: list[str]) -> tuple[list[str], list[str]]:
    """拆分有效/无效 skill 名（去重；空名与含路径分隔符的视为无效）。"""
    unique = list(dict.fromkeys((s or "").strip() for s in skills or []))
    valid: list[str] = []
    ignored: list[str] = []
    for name in unique:
        if name and "/" not in name and "\\" not in name and find_skill_dir(name):
            valid.append(name)
        elif name:
            ignored.append(name)
    return valid, ignored


def _available_skill_names() -> list[str]:
    return sorted(
        p.name
        for p in SKILLS_DIR.iterdir()
        if p.is_dir() and not p.name.startswith(".")
    )


class SkillAgentService:
    """通用 skill 执行应用服务：按传入 skill 清单创建单个 ReActAgent 绑定后执行。

    - skills 去重；未知 skill 忽略并在输出中回显，全部无效则报错
    - 单个 ReActAgent 绑定全部有效 skill，一次 invoke 顺序执行
    - contextvars 携带 approvalNo，供 get_data_by_topics 取数
    - KV cache 算力亲和（开启时）：每请求独立 uuid 缓存会话（自指根），
      请求内多轮推理自动携带 agent_hint 身份并做窗口差异驱逐，
      请求结束 release_kvc 驱逐整棵缓存树
    """

    async def execute(self, approval_no: str, skills: list[str]) -> SkillAgentResult:
        s = get_settings()
        if not s.has_llm:
            raise ValueError(
                "LLM_API_KEY 未配置，请在 .env 中填写 LLM_API_KEY/LLM_BASE_URL/LLM_MODEL_NAME"
            )
        valid, ignored = _resolve_skill_names(skills)
        if not valid:
            raise ValueError(
                f"skills {skills} 均未在 resources/skills 下找到，"
                f"可用的 skill：{_available_skill_names()}"
            )

        runtime = get_kv_cache_runtime(s)
        session_uuid = str(uuid.uuid4()) if runtime is not None else None
        session = None
        token = set_current_approval_no(approval_no)
        try:
            agent = await build_react_agent(
                agent_id="skill-agent",
                agent_name=get_skill_agent_name(),
                description=get_skill_agent_description(),
                system_prompt=get_skill_agent_system_prompt(),
                skill_names=valid,
                settings=s,
                parallel_tool_calls=True,
                enable_kv_cache_affinity=runtime is not None,
            )
            query = (
                f"审批单号：{approval_no}。"
                f"本次需执行的 skill 清单：{valid}。"
                + (f"以下 skill 未知已忽略：{ignored}。" if ignored else "")
                + "请依次执行清单中的全部 skill，最后输出 JSON 汇总。"
            )
            inputs = {"query": query, "conversation_id": session_uuid or approval_no}
            if runtime is not None:
                session = create_agent_session(
                    session_id=session_uuid,
                    card=agent.card,
                    kv_cache_runtime=runtime,
                )
                logger.info(
                    "[SkillAgent KVC] cache session created: approval_no=%s session_id=%s skills=%s",
                    approval_no,
                    session_uuid,
                    valid,
                )
                await session.pre_run(inputs=inputs)
            result = await agent.invoke(inputs, session=session)
        finally:
            reset_current_approval_no(token)
            if session is not None:
                released = await session.release_kvc()
                logger.info(
                    "[SkillAgent KVC] cache session released: session_id=%s released=%s",
                    session_uuid,
                    released,
                )
                if not released:
                    logger.warning(
                        "[SkillAgent KVC] cache evict failed or skipped: session_id=%s "
                        "(网关不可达/无亲和插件/动作超时，已 fail-open)",
                        session_uuid,
                    )
                await session.post_run()

        output = result.get("output", "") if isinstance(result, dict) else str(result)
        parsed = extract_json_node(output)
        data: dict[str, Any]
        if isinstance(parsed, dict):
            data = parsed
        elif parsed is not None:
            data = {"result": parsed}
        else:
            data = {"result": output}
        data.setdefault("approvalNo", approval_no)
        data.setdefault("skills_bound", valid)
        data.setdefault(
            "kv_cache",
            {"enabled": session_uuid is not None, "session_id": session_uuid},
        )
        if ignored:
            data.setdefault("skills_ignored", ignored)
        return SkillAgentResult(approval_no=approval_no, output=data)
