from __future__ import annotations

from src.config import Settings, get_settings

try:
    from openjiuwen.extensions.observability.config import ObservabilityConfig
    from openjiuwen.extensions.observability.setup import (
        init_observability,
        is_initialized,
        shutdown_observability,
    )

    _OBS_AVAILABLE = True
except Exception:
    _OBS_AVAILABLE = False


def init_observability(settings: Settings | None = None) -> bool:
    """初始化 Langfuse 可观测性。未配置 Key 或未安装依赖时静默跳过。

    必须在 Runner.start() 之前调用，以便回调框架在事件触发前就位。
    """
    s = settings or get_settings()
    if not _OBS_AVAILABLE or not s.has_langfuse:
        return False
    try:
        cfg = ObservabilityConfig(
            enabled=True,
            service_name="credit-investigation-agent",
            exporter="otlp_http",
            endpoint=s.langfuse_otlp_endpoint,
            langfuse_public_key=s.langfuse_public_key,
            langfuse_secret_key=s.langfuse_secret_key,
            backend="langfuse",
        )
        init_observability(cfg)
        return is_initialized()
    except Exception:
        return False


def shutdown_observability() -> None:
    if not _OBS_AVAILABLE:
        return
    try:
        shutdown_observability()
    except Exception:
        pass
