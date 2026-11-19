from __future__ import annotations

from fastapi import APIRouter, HTTPException

from src.schemas.dto import SurveyRequest, SurveyResult
from src.services.survey_service import SurveyService

router = APIRouter(prefix="/api/agents/survey", tags=["survey"])

_service = SurveyService()


@router.post("/execute", response_model=SurveyResult)
async def execute_survey(request: SurveyRequest):
    """执行贷前调查。根据 task 动态路由到对应子智能体，返回汇聚后的调查结果。"""
    try:
        result = await _service.execute(request.approval_no, request.task)
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e))
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"调查执行失败: {e}")
    return result
