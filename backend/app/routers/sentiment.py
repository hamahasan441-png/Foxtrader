"""Authoritative Community Outlook API.

Android and web read this. They do not poll Myfxbook themselves.
"""

from __future__ import annotations

from fastapi import APIRouter, Query, Request

router = APIRouter(prefix="/api/v1/sentiment", tags=["sentiment"])


@router.get("")
def sentiment_board(
    request: Request,
    symbol: str | None = Query(None, min_length=2, max_length=16),
    limit: int = Query(200, ge=1, le=500),
    offset: int = Query(0, ge=0),
) -> dict:
    store = request.app.state.sentiment
    wanted = symbol.strip().upper() if symbol else None
    return request.app.state.sentiment_board(store, limit=limit, offset=offset, symbol=wanted)
