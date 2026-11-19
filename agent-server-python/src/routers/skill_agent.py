from __future__ import annotations

from fastapi import APIRouter, HTTPException

from src.schemas.dto import SkillAgentRequest, SkillAgentResult
from src.services.skill_agent_service import SkillAgentService

router = APIRouter(prefix="/api/agents/skill", tags=["skill"])

_service = SkillAgentService()


@router.post("/execute", response_model=SkillAgentResult)
async def execute_skill_agent(request: SkillAgentRequest):
    """执行通用 skill 智能体。创建一个 ReActAgent 绑定指定的 skills 后执行。"""
    if not request.skills:
        raise HTTPException(status_code=400, detail="skills 不能为空")
    try:
        result = await _service.execute(request.approval_no, request.skills)
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e))
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"skill 执行失败: {e}")
    return result
