import hashlib
import hmac
import json
import unittest
import uuid
from unittest.mock import patch

import httpx

from agent.service import MODEL, ENDPOINT, service

STEP = {"question": "全是缺货造成的吗", "stores": 1, "required": [{"tool": "breakdown", "position": 0}], "initial": {"compare.0.net": "-700.00"}, "history": []}
CALL = {"type": "function_call", "name": "breakdown", "arguments": '{"position":0}', "call_id": "call_1"}
HISTORY = [{"call": "call_1", "tool": "breakdown", "position": 0, "facts": {"breakdown.0.item_1": "-480.00"}}]


def message(ref):
    verdict = {"check": "stock_log", "refs": [ref]}
    return {"type": "message", "content": [{"type": "output_text", "text": json.dumps(verdict)}]}


class ServiceTest(unittest.IsolatedAsyncioTestCase):
    def client_for(self, app):
        client = httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://agent")
        self.addAsyncCleanup(client.aclose)
        return client

    async def asyncSetUp(self):
        self.nonce = str(uuid.uuid4())
        self.token = uuid.uuid4().hex
        self.headers = {"Authorization": "Bearer "+self.token, "X-Request-Id": self.nonce}
        with patch.dict("os.environ", {"TW_AGENT_TOKEN": self.token, "OPENAI_API_KEY": uuid.uuid4().hex},
                        clear=True):
            app = service()
        await self.enterAsyncContext(app.router.lifespan_context(app))
        self.client = self.client_for(app)

    async def test_disabled_and_private(self):
        with patch.dict("os.environ", {}, clear=True):
            disabled = self.client_for(service())
        self.assertFalse((await disabled.get("/health")).json()["ready"])
        self.assertEqual((await disabled.post("/step")).status_code, 503)
        self.assertEqual((await self.client.post("/step")).status_code, 403)
        for fields in ({"tenant": "malicious"}, {"history": HISTORY*7}, {"stores": 0},
                       {"history": [HISTORY[0] | {"tool": "export"}]}):
            self.assertEqual((await self.client.post("/step", json=STEP | fields, headers=self.headers)).status_code, 400)

    async def request(self, output, history):
        data = {"model": MODEL, "status": "completed", "output": [output], "usage": {
            "input_tokens": 200, "output_tokens": 20, "input_tokens_details": {"cached_tokens": 0}}}
        reply = httpx.Response(200, json=data, request=httpx.Request("POST", ENDPOINT))
        with patch.object(httpx.AsyncHTTPTransport, "handle_async_request", return_value=reply) as post:
            response = (await self.client.post("/step", json=STEP | {"history": history}, headers=self.headers))
            self.assertEqual(str(post.call_args.args[0].url), ENDPOINT)
            self.sent = json.loads(post.call_args.args[0].content)
            self.assertFalse(self.sent["store"])
            self.assertNotIn(self.token, json.dumps(self.sent))
        return response

    async def test_step_and_replay(self):
        res = await self.request(CALL, [])
        self.assertEqual(res.json()["tool"], "breakdown")
        expected = hmac.new(self.token.encode(), self.nonce.encode()+res.content, hashlib.sha256).hexdigest()
        self.assertEqual(res.headers["X-Response-Mac"], expected)
        self.assertEqual(self.sent["tool_choice"], {"type": "function", "name": "breakdown"})
        self.assertEqual(len(self.sent["tools"]), 5)
        answer = await self.request(message("breakdown.0.item_1"), HISTORY)
        self.assertEqual(self.sent["input"][-1]["call_id"], "call_1")
        self.assertEqual(answer.json()["refs"], ["breakdown.0.item_1"])
        self.assertEqual(answer.json()["inputTokens"], 200)

    async def test_required_store(self):
        data = STEP | {"stores": 2, "required": [{"tool": "breakdown", "position": 1}]}
        with patch.dict(STEP, data):
            self.assertEqual((await self.request(CALL, [])).status_code, 502)
            call = CALL | {"arguments": '{"position":1}'}
            self.assertEqual((await self.request(call, [])).json()["position"], 1)
            tool = next(t for t in self.sent["tools"] if t["name"] == "breakdown")
            self.assertEqual(tool["parameters"]["properties"]["position"]["enum"], [1])

    async def test_untrusted_output(self):
        for output, history in [(message("compare.0.net"), []), (message("unknown"), HISTORY),
                                (CALL | {"name": "transactions"}, []), (CALL | {"name": "export"}, []), (CALL | {"arguments": '{"position":2}'}, []),
                                (CALL, HISTORY*6), (CALL, HISTORY)]:
            res = await self.request(output, history)
            self.assertEqual(res.status_code, 502)
            self.assertEqual(res.json(), {"reason": "invalid_output"})

    async def test_provider_connection_scope(self):
        transports = []

        async def upstream(transport, request):
            transports.append(transport)
            self.assertNotIn("cookie", request.headers)
            return httpx.Response(503, headers={"Set-Cookie": "session=private; Path=/"},
                                  text="sensitive", request=request)

        with patch.object(httpx.AsyncHTTPTransport, "handle_async_request", upstream):
            for _ in range(2):
                with self.assertLogs("agent.service", "WARNING") as logs:
                    res = await self.client.post("/step", json=STEP, headers=self.headers)
                self.assertEqual(logs.output, ["WARNING:agent.service:Model request failed status=503"])
                self.assertEqual(res.status_code, 502)
                self.assertEqual(res.json(), {"reason": "provider"})
        self.assertEqual(len(transports), 2)
        self.assertIs(transports[0], transports[1])

    async def test_timeout_and_error(self):
        for exc, status in [(httpx.ReadTimeout("sensitive"), 504), (httpx.ConnectError("sensitive"), 502)]:
            with patch.object(httpx.AsyncHTTPTransport, "handle_async_request", side_effect=exc):
                res = (await self.client.post("/step", json=STEP, headers=self.headers))
                self.assertEqual(res.status_code, status)
                self.assertNotIn("sensitive", res.text)
