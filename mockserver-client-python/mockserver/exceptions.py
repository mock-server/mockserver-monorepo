from __future__ import annotations

import json
from typing import Any


class MockServerError(Exception):
    pass


class MockServerConnectionError(MockServerError):
    pass


MAX_ERROR_BODY = 1048576
_TRUNCATED = "\n[truncated by the client]"


def _capped(value: str) -> str:
    if len(value) <= MAX_ERROR_BODY:
        return value
    return value[:MAX_ERROR_BODY] + _TRUNCATED


def _error_json(body: str | None) -> dict | None:
    if not isinstance(body, str) or not body.strip().startswith("{"):
        return None
    try:
        parsed = json.loads(body)
    except ValueError:
        return None
    return parsed if isinstance(parsed, dict) else None


def _server_text(status: int, body: str | None, parsed: dict | None) -> str:
    if parsed is not None:
        for field in ("text", "message", "error"):
            if isinstance(parsed.get(field), str):
                return parsed[field]
    return body if body else f"HTTP {status}"


class MockServerServerError(MockServerError):
    """An error answer from MockServer: the request reached it and was refused,
    or failed inside it.

    ``str(error)`` is the server's own text, unchanged: the ``text`` of its
    error JSON (or an older server's JSON ``message`` or ``error``), else the
    body as sent (an older server answers in text), else ``HTTP <status>``.
    ``kind``, ``problems`` and ``fix`` come from the error JSON and are
    ``None``, ``[]`` and ``None`` for any other body. Match on ``kind`` and
    ``status``, not on the wording. The message and ``body`` are each cut to
    ``MAX_ERROR_BODY`` characters, with a ``[truncated by the client]`` line.
    """

    def __init__(
        self,
        message: str,
        status: int | None = None,
        kind: str | None = None,
        problems: list[dict[str, Any]] | None = None,
        fix: str | None = None,
        body: str | None = None,
    ) -> None:
        super().__init__(message)
        self.status = status
        self.kind = kind
        self.problems = problems if problems is not None else []
        self.fix = fix
        self.body = body

    @classmethod
    def from_response(cls, status: int, body: str | None):
        """The error for an answer with this status and body."""
        parsed = _error_json(body)
        kind = parsed.get("kind") if parsed is not None else None
        fix = parsed.get("fix") if parsed is not None else None
        problems = parsed.get("problems") if parsed is not None else None
        return cls(
            _capped(_server_text(status, body, parsed)),
            status=status,
            kind=kind if isinstance(kind, str) else None,
            problems=[p for p in problems if isinstance(p, dict)] if isinstance(problems, list) else [],
            fix=fix if isinstance(fix, str) else None,
            body=_capped(body) if body is not None else "",
        )


class MockServerVerificationError(MockServerServerError, AssertionError):
    """A failed verification (406): ``str(error)`` is the server's whole report."""


class MockServerCallbackError(MockServerError):
    pass


class MockServerWebSocketError(MockServerError):
    pass
