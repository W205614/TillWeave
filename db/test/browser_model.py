"""Isolated browser fixture. Replace only the provider's HTTP transport."""
import asyncio
import json
import os
import secrets
from pathlib import Path
from unittest.mock import patch

import httpx
import uvicorn

from agent.service import ENDPOINT, MODEL, service


def respond(payload):
    request = json.loads(payload["input"][0]["content"])
    calls = [item for item in payload["input"] if item.get("type") == "function_call"]
    choice = payload["tool_choice"]
    refs = payload["text"]["format"]["schema"]["properties"]["refs"]["items"]["enum"]
    if isinstance(choice, dict):
        name = choice["name"]
        fn = next(t for t in payload["tools"] if t["name"] == name)
        position, = fn["parameters"]["properties"]["position"]["enum"]
    else:
        # Return a plausible but insufficient citation for the unfocused counterexample.
        if request["question"].startswith("缺货前就开始掉了吗") and "coverage.0.focus" not in request["evidence"]:
            refs = ["compare.0.net"]
        check = "stock_log" if request["question"].startswith("全是缺货") else "orders"
        verdict = {"check": check, "refs": refs}
        return {"type": "message", "content": [{"type": "output_text", "text": json.dumps(verdict)}]}
    return {"type": "function_call", "name": name, "arguments": json.dumps({"position": position}),
            "call_id": f"call_{len(calls)}"}


async def upstream(transport, request):
    assert str(request.url) == ENDPOINT
    if Path("/tmp/hold").exists():
        Path("/tmp/started").touch()
        while not Path("/tmp/resume").exists():
            await asyncio.sleep(.05)
    payload = json.loads(request.content)
    assert not payload["store"]
    assert not any(marker in str(payload["input"]) for marker in ("RICE", "OTHER", "招牌饭", "A 店", "B 店"))
    return httpx.Response(200, json={"model": MODEL, "status": "completed", "output": [respond(payload)],
        "usage": {"input_tokens": 200, "output_tokens": 20, "input_tokens_details": {"cached_tokens": 0}}})


if __name__ == "__main__":
    os.environ["OPENAI_API_KEY"] = secrets.token_hex(32)
    with patch.object(httpx.AsyncHTTPTransport, "handle_async_request", upstream):
        uvicorn.run(service(), host="127.0.0.1", port=8000, access_log=False)
