from __future__ import annotations

from openjiuwen.core.kv_cache.kv_cache_runtime import KVCacheRuntime
from openjiuwen.core.kv_cache.kv_cache_runtime_config import KVCacheRuntimeConfig

from src.config import Settings, get_settings
from src.core.llm import create_llm_model

_runtime: KVCacheRuntime | None = None


def get_kv_cache_runtime(settings: Settings | None = None) -> KVCacheRuntime | None:
    """进程级 KVCacheRuntime 单例；开关关闭或未配置 LLM 时返回 None。

    binding_provider 为冷会话兜底绑定（尚未发生推理即 suspend/release 时使用）。
    """
    s = settings or get_settings()
    if not s.kv_cache_affinity_enabled or not s.has_llm:
        return None
    global _runtime
    if _runtime is None:
        _runtime = KVCacheRuntime(
            KVCacheRuntimeConfig(),
            binding_provider=lambda: create_llm_model(s),
        )
    return _runtime


async def close_kv_cache_runtime() -> None:
    """进程关闭兜底：取消在途动作并按 root 有界驱逐全部残留缓存。"""
    global _runtime
    if _runtime is None:
        return
    runtime, _runtime = _runtime, None
    try:
        await runtime.close()
    except Exception:
        pass
