from __future__ import annotations

from contextlib import asynccontextmanager

from fastapi import FastAPI

from src.config import get_settings
from src.core.kv_cache import close_kv_cache_runtime
from src.core.observability import init_observability, shutdown_observability
from src.routers.health import router as health_router
from src.routers.review import router as review_router
from src.routers.skill_agent import router as skill_agent_router
from src.routers.survey import router as survey_router


@asynccontextmanager
async def lifespan(app: FastAPI):
    s = get_settings()
    init_observability(s)
    from openjiuwen.core.runner import Runner

    await Runner.start()
    try:
        yield
    finally:
        await Runner.stop()
        await close_kv_cache_runtime()
        shutdown_observability()


app = FastAPI(
    title="贷前调查分析智能体",
    description="基于 openjiuwen Workflow fork-join 的贷前调查分析服务",
    version="1.0.0",
    lifespan=lifespan,
)

app.include_router(health_router)
app.include_router(survey_router)
app.include_router(review_router)
app.include_router(skill_agent_router)
