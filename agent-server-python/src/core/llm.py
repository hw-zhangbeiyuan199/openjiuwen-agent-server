from __future__ import annotations

from openjiuwen.core.foundation.llm import (
    Model,
    ModelClientConfig,
    ModelRequestConfig,
)

from src.config import Settings, get_settings


def create_llm_client_config(settings: Settings | None = None) -> ModelClientConfig:
    s = settings or get_settings()
    if not s.llm_api_key:
        raise ValueError("LLM_API_KEY 未配置，请在 .env 中填写 LLM_API_KEY")
    kwargs: dict = dict(
        client_provider=s.llm_client_provider,
        api_key=s.llm_api_key,
        api_base=s.llm_base_url,
        verify_ssl=False,
        max_retries=2,
        timeout=86400.0,
        stream_first_chunk_timeout=None,
        stream_idle_timeout=None,
    )
    if s.kv_cache_affinity_enabled:
        kwargs["extensions"] = {"kv_cache": {"mode": "affinity"}}
    return ModelClientConfig(**kwargs)


def create_llm_request_config(settings: Settings | None = None) -> ModelRequestConfig:
    s = settings or get_settings()
    return ModelRequestConfig(
        model=s.llm_model_name,
        temperature=s.llm_temperature,
        max_tokens=s.llm_max_tokens,
    )


def create_llm_model(settings: Settings | None = None) -> Model:
    return Model(
        model_client_config=create_llm_client_config(settings),
        model_config=create_llm_request_config(settings),
    )
