from __future__ import annotations

from fastapi import APIRouter, HTTPException

from src.schemas.dto import ReviewRequest, ReviewResult
from src.services.review_service import ReviewService

router = APIRouter(prefix="/api/agents/review", tags=["review"])

_service = ReviewService()


@router.post("/execute", response_model=ReviewResult)
async def execute_review(request: ReviewRequest):
    """执行审查审批。根据 riskIds 经 N:1 映射解析为 skill 清单，并发执行后汇总。"""
    if not request.risk_ids:
        raise HTTPException(status_code=400, detail="riskIds 不能为空")
    try:
        result = await _service.execute(request.approval_no, request.risk_ids)
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e))
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"审查执行失败: {e}")
    return result
