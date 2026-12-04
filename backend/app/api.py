"""FastAPI application factory.

Wires the health check and the market router, selects the provider from
settings, and enables permissive CORS for local development. The heavy lifting
lives in `app.core` (pure, framework-free); this module is intentionally thin.
"""

from __future__ import annotations

import logging
import os
import tempfile
from contextlib import asynccontextmanager

from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware

from app.config import Settings
from app.core.auth import AuthService
from app.core.persistence import build_stores
from app.core.providers.registry import build_provider
from app.core.ratelimit import RateLimiter
from app.core.sync_store import SyncStore
from app.logging_setup import configure_logging
from app.middleware import LoggingMiddleware, RateLimitMiddleware

logger = logging.getLogger(__name__)


def create_app(settings: Settings | None = None) -> FastAPI:
    configure_logging()
    settings = settings or Settings.from_env()
    provider = build_provider(settings.provider)
    sentiment_path = _sentiment_path(settings)
    from app.core.sentiment.service import board as sentiment_board
    from app.core.sentiment.service import start_collector
    from app.core.sentiment.store import SentimentStore

    sentiment = SentimentStore(sentiment_path)

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        stop = None
        if settings.sentiment_collect:
            stop = start_collector(app.state.sentiment)
        yield
        if stop is not None:
            stop()

    app = FastAPI(title=settings.app_name, version=settings.version, lifespan=lifespan)
    app.state.settings = settings
    app.state.provider = provider
    app.state.sentiment = sentiment
    app.state.sentiment_board = sentiment_board

    # Auth + cloud-sync stores. Default (from_env) is the durable SQLite
    # backend; direct construction / tests default to in-memory. Both backends
    # share the same store interface, so this is a one-line swap for a future
    # PostgreSQL/Redis implementation.
    auth_store, sync_persist = build_stores(settings.store_backend, settings.db_path)
    app.state.auth = AuthService(auth_store)
    app.state.sync_store = SyncStore(sync_persist)

    # A wildcard allow-origin ("*") can never carry credentials: browsers
    # reject a credentialed response whose `Access-Control-Allow-Origin` is
    # "*" (they require an explicit origin echo). Enabling both would either
    # break credentialed cross-origin calls at the browser or — if a middleware
    # naively echoes the origin — allow any site to read authenticated
    # responses. We therefore force-disable credentials whenever the origin
    # list contains a wildcard, and log a hard warning so the misconfiguration
    # is never silent.
    origins = settings.cors_origins
    wildcard = "*" in origins
    allow_credentials = settings.allow_credentials and not wildcard
    if settings.allow_credentials and wildcard:
        logger.warning(
            "CORS: allow_credentials=True is incompatible with a wildcard "
            "allow_origin; credentials have been disabled. Set FOX_CORS_ORIGINS "
            "to an explicit origin list to allow credentialed requests."
        )

    app.add_middleware(
        CORSMiddleware,
        allow_origins=origins,
        allow_credentials=allow_credentials,
        allow_methods=["*"],
        allow_headers=["*"],
    )

    # Structured request logging + auth/sync + market rate limiting. Rate limiting
    # is opt-out via settings (FOX_RATE_LIMIT_ENABLED=false). Market data gets a
    # higher-throughput bucket because legitimate clients poll it frequently.
    if settings.rate_limit_enabled:
        auth_limiter = RateLimiter(
            settings.rate_limit_auth_per_window,
            settings.rate_limit_window_seconds,
        )
        market_limiter = RateLimiter(
            settings.rate_limit_market_per_window,
            settings.rate_limit_market_window_seconds,
        )
        app.add_middleware(
            RateLimitMiddleware, limiter=auth_limiter, market_limiter=market_limiter
        )
    app.add_middleware(LoggingMiddleware)

    @app.get("/health", tags=["health"])
    def health() -> dict[str, str]:
        return {
            "status": "ok",
            "service": settings.app_name,
            "version": settings.version,
            "provider": provider.name,
            "store": settings.store_backend,
        }

    # Import here so `app.core` stays importable without FastAPI installed
    # (the pure core and its tests never import this module).
    from app.routers.auth import router as auth_router
    from app.routers.market import router as market_router
    from app.routers.sentiment import router as sentiment_router
    from app.routers.sync import router as sync_router

    app.include_router(market_router)
    app.include_router(sentiment_router)
    app.include_router(auth_router)
    app.include_router(sync_router)
    return app


def _sentiment_path(settings: Settings) -> str:
    if settings.sentiment_db:
        return settings.sentiment_db
    if settings.store_backend == "sqlite":
        return settings.db_path
    return os.path.join(tempfile.gettempdir(), "foxtrader-sentiment.db")


app = create_app()
