from __future__ import annotations

import os
from functools import lru_cache
from pathlib import Path

from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict

PROJECT_ROOT = Path(__file__).resolve().parent.parent
RESOURCES_DIR = PROJECT_ROOT / "resources"
SKILLS_DIR = RESOURCES_DIR / "skills"
DATA_DIR = RESOURCES_DIR / "data"
SUB_AGENTS_YML = RESOURCES_DIR / "sub-agents.yml"
REVIEW_SKILLS_YML = RESOURCES_DIR / "review-skills.yml"
SKILL_AGENT_YML = RESOURCES_DIR / "skill-agent.yml"
PROMPTS_YML = RESOURCES_DIR / "prompts.yml"


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
        case_sensitive=False,
    )

    llm_client_provider: str = Field(default="OpenAI", alias="LLM_CLIENT_PROVIDER")
    llm_api_key: str = Field(default="", alias="LLM_API_KEY")
    llm_base_url: str = Field(
        default="https://dashscope.aliyuncs.com/compatible-mode/v1",
        alias="LLM_BASE_URL",
    )
    llm_model_name: str = Field(default="qwen-plus", alias="LLM_MODEL_NAME")
    llm_temperature: float = Field(default=0.3, alias="LLM_TEMPERATURE")
    llm_max_tokens: int = Field(default=2048, alias="LLM_MAX_TOKENS")
    agent_max_iterations: int = Field(default=25, alias="AGENT_MAX_ITERATIONS")

    langfuse_public_key: str = Field(default="", alias="LANGFUSE_PUBLIC_KEY")
    langfuse_secret_key: str = Field(default="", alias="LANGFUSE_SECRET_KEY")
    langfuse_otlp_endpoint: str = Field(
        default="https://cloud.langfuse.com/api/public/otel",
        alias="LANGFUSE_OTLP_ENDPOINT",
    )

    sys_operation_id: str = "credit_sys_op"

    workflow_execute_timeout: float = Field(
        default=300, alias="WORKFLOW_EXECUTE_TIMEOUT"
    )

    kv_cache_affinity_enabled: bool = Field(
        default=False, alias="KV_CACHE_AFFINITY_ENABLED"
    )

    @property
    def has_llm(self) -> bool:
        return (
            bool(self.llm_api_key)
            and bool(self.llm_base_url)
            and bool(self.llm_model_name)
        )

    @property
    def has_langfuse(self) -> bool:
        return bool(self.langfuse_public_key) and bool(self.langfuse_secret_key)


@lru_cache
def get_settings() -> Settings:
    s = Settings()
    os.environ.setdefault("WORKFLOW_EXECUTE_TIMEOUT", str(s.workflow_execute_timeout))
    return s
