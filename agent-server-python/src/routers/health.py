from __future__ import annotations

from fastapi import APIRouter

from src.config import get_settings

router = APIRouter()


@router.get("/health")
async def health():
    s = get_settings()
    return {"status": "ok", "llm_configured": s.has_llm, "model": s.llm_model_name}
