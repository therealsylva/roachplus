import asyncio
import hashlib
import hmac
import json
import logging
import os
import re
import secrets
from dataclasses import dataclass, field
from pathlib import Path
from urllib.parse import quote

from aiohttp import WSMsgType, web

FILES = Path(__file__).with_name("static")
ITEM = re.compile(r"[a-zA-Z0-9_-]+:[0-9]+")
STATE = web.AppKey("state", object)
MAX_TRANSFERS = 6
MAX_NOTIFICATIONS = 100
CHUNK = 64 * 1024
LOGGER = logging.getLogger(__name__)


@dataclass
class Transfer:
    device: web.WebSocketResponse
    ready: asyncio.Future
    chunks: asyncio.Queue = field(default_factory=lambda: asyncio.Queue(maxsize=2))
    cancelled: asyncio.Event = field(default_factory=asyncio.Event)
    started: bool = False


class Relay:
    def __init__(self, admin_key, burner_key):
        if not admin_key or not burner_key or admin_key == burner_key:
            raise ValueError("Set distinct ROACH_ADMIN_KEY and ROACH_BURNER_KEY values.")
        self.admin_key = admin_key
        self.burner_key = burner_key
        self.session = hashlib.sha256(("roach-admin:" + admin_key).encode()).hexdigest()
        self.device = None
        self.pending = {}
        self.transfers = {}
        self.listeners = set()
        self.notifications = {}
        self.notification_ready = None
        self.slots = asyncio.Semaphore(MAX_TRANSFERS)

    def publish(self, event):
        for listener in self.listeners:
            if listener.full():
                listener.get_nowait()
            listener.put_nowait(event)

    def remember_notification(self, message):
        identifier = message.get("id") or secrets.token_hex(16)
        if not isinstance(identifier, str) or len(identifier) > 512:
            return None
        event = {
            "type": "notification",
            "id": identifier,
            "app": str(message.get("app", ""))[:256],
            "title": str(message.get("title", ""))[:1024],
            "text": str(message.get("text", ""))[:4096],
            "time": message.get("time") if isinstance(message.get("time"), int) else 0,
        }
        self.notifications.pop(identifier, None)
        self.notifications[identifier] = event
        if len(self.notifications) > MAX_NOTIFICATIONS:
            del self.notifications[next(iter(self.notifications))]
        return event

    def snapshot(self):
        return {
            "type": "notification_snapshot",
            "items": list(self.notifications.values()),
            "ready": self.notification_ready,
        }

    def online(self):
        return self.device is not None and not self.device.closed


@web.middleware
async def protect(request, handler):
    state = request.app[STATE]
    if request.path == "/device" or request.path.startswith("/upload/"):
        key = "Bearer " + state.burner_key
        if not matches(request.headers.get("Authorization", ""), key):
            raise web.HTTPUnauthorized()
    if request.path.startswith("/api/") and request.path != "/api/session":
        if not matches(request.cookies.get("roach_admin", ""), state.session):
            raise web.HTTPUnauthorized()
    return await handler(request)


def matches(provided, expected):
    return hmac.compare_digest(provided.encode(), expected.encode())


async def headers(_request, response):
    response.headers["Cache-Control"] = "no-store"
    response.headers["X-Content-Type-Options"] = "nosniff"
    response.headers["Referrer-Policy"] = "no-referrer"
    response.headers["Content-Security-Policy"] = (
        "default-src 'self'; img-src 'self'; frame-ancestors 'none'; base-uri 'none'"
    )


async def session(request):
    state = request.app[STATE]
    if not matches(request.headers.get("Authorization", ""), "Bearer " + state.admin_key):
        raise web.HTTPUnauthorized()
    response = web.Response(status=204)
    response.set_cookie(
        "roach_admin", state.session, secure=True, httponly=True, samesite="Strict", path="/api"
    )
    return response


async def device_connection(request):
    state = request.app[STATE]
    ws = web.WebSocketResponse(heartbeat=20, max_msg_size=256 * 1024)
    await ws.prepare(request)
    previous = state.device
    state.device = ws
    state.notifications.clear()
    state.notification_ready = None
    if previous is not None:
        await previous.close(code=1001, message=b"Replaced")
    LOGGER.info("Burner connected")
    state.publish({"type": "status", "connected": True})
    if previous is not None:
        state.publish(state.snapshot())
    try:
        async for message in ws:
            if message.type != WSMsgType.TEXT:
                continue
            try:
                event = json.loads(message.data)
            except ValueError:
                continue
            if not isinstance(event, dict) or ws is not state.device:
                continue
            kind = event.get("type")
            if kind == "notification":
                notification = state.remember_notification(event)
                if notification:
                    state.publish(notification)
                continue
            if kind == "notification_snapshot":
                items = event.get("items")
                if isinstance(items, list):
                    state.notifications.clear()
                    state.notification_ready = event.get("ready") is True
                    for item in items[:MAX_NOTIFICATIONS]:
                        if isinstance(item, dict):
                            state.remember_notification(item)
                    state.publish(state.snapshot())
                continue
            if kind == "notification_removed" and isinstance(event.get("id"), str):
                identifier = event["id"]
                if state.notifications.pop(identifier, None) is not None:
                    state.publish({"type": kind, "id": identifier})
                continue
            identifier = event.get("id")
            if not isinstance(identifier, str):
                continue
            entry = state.pending.get(identifier)
            if entry and entry[0] is ws and not entry[1].done():
                entry[1].set_result(event)
            transfer = state.transfers.get(identifier)
            if transfer and transfer.device is ws and kind == "error" and not transfer.ready.done():
                transfer.ready.set_result(None)
    finally:
        if state.device is ws:
            state.device = None
            LOGGER.info("Burner disconnected (WebSocket close code: %s)", ws.close_code)
            state.notifications.clear()
            state.notification_ready = None
            state.publish({"type": "status", "connected": False})
        for peer, pending in state.pending.values():
            if peer is ws and not pending.done():
                pending.set_result(None)
        for transfer in state.transfers.values():
            if transfer.device is ws and not transfer.ready.done():
                transfer.ready.set_result(None)
    return ws


async def events(request):
    state = request.app[STATE]
    listener = asyncio.Queue(maxsize=25)
    listener.put_nowait({"type": "status", "connected": state.online()})
    if state.notification_ready is not None or state.notifications:
        listener.put_nowait(state.snapshot())
    state.listeners.add(listener)
    response = web.StreamResponse(headers={"Content-Type": "text/event-stream"})
    try:
        await response.prepare(request)
        while True:
            try:
                event = await asyncio.wait_for(listener.get(), 15)
            except TimeoutError:
                await response.write(b": heartbeat\n\n")
                continue
            await response.write(("data: " + json.dumps(event) + "\n\n").encode())
    except ConnectionError:
        pass
    finally:
        state.listeners.discard(listener)
    return response


def connected_device(state):
    if not state.online():
        raise web.HTTPServiceUnavailable(text="Burner disconnected.")
    return state.device


async def device_request(state, command, timeout=15):
    device = connected_device(state)
    identifier = secrets.token_hex(16)
    future = asyncio.get_running_loop().create_future()
    state.pending[identifier] = device, future
    try:
        await device.send_json({**command, "id": identifier})
        reply = await asyncio.wait_for(future, timeout)
    except TimeoutError:
        raise web.HTTPGatewayTimeout(text="Burner did not respond.") from None
    except ConnectionError:
        raise web.HTTPServiceUnavailable(text="Burner disconnected.") from None
    finally:
        state.pending.pop(identifier, None)
    if not reply or reply.get("type") != command["type"]:
        raise web.HTTPServiceUnavailable(text="Media unavailable.")
    return reply


async def media(request):
    try:
        page = int(request.query.get("page", "0"))
    except ValueError:
        raise web.HTTPBadRequest() from None
    folder = request.query.get("folder")
    if page < 0 or page > 1_000_000 or (folder is not None and len(folder) > 4096):
        raise web.HTTPBadRequest()
    command = {"type": "list", "page": page}
    if folder is not None:
        command["folder"] = folder
    reply = await device_request(request.app[STATE], command)
    result = {"items": reply.get("items", []), "more": bool(reply.get("more"))}
    if reply.get("folderIndex") is True:
        result["folderIndex"] = True
    return web.json_response(result)


async def folders(request):
    reply = await device_request(request.app[STATE], {"type": "folders"}, timeout=30)
    return web.json_response({"folders": reply.get("folders", [])})


async def close_burner(app):
    state = app[STATE]
    if state.online():
        await state.device.close(code=1012, message=b"Relay restarting")


async def status(request):
    return web.json_response({"connected": request.app[STATE].online()})


async def forward_file(request):
    state = request.app[STATE]
    async with state.slots:
        return await transfer_file(request)


async def transfer_file(request):
    state = request.app[STATE]
    device = connected_device(state)
    item = request.match_info["item"]
    mode = request.match_info["mode"]
    if not ITEM.fullmatch(item) or mode not in {"thumb", "download"}:
        raise web.HTTPNotFound()
    identifier = secrets.token_hex(16)
    transfer = Transfer(device, asyncio.get_running_loop().create_future())
    state.transfers[identifier] = transfer
    response = None
    try:
        await device.send_json({"type": mode, "id": identifier, "item": item})
        metadata = await asyncio.wait_for(transfer.ready, 25)
        if metadata is None:
            raise web.HTTPNotFound(text="Media unavailable.")
        name, length = metadata
        response = web.StreamResponse(headers={
            "Content-Type": "image/jpeg" if mode == "thumb" else "application/octet-stream",
            "Content-Length": str(length),
        })
        if mode == "download":
            response.headers["Content-Disposition"] = "attachment; filename*=UTF-8''" + quote(name, safe="")
        await response.prepare(request)
        remaining = length
        while remaining:
            chunk = await asyncio.wait_for(transfer.chunks.get(), 30)
            if chunk is None:
                raise ConnectionError("Burner ended the transfer early")
            await response.write(chunk)
            remaining -= len(chunk)
    except (ConnectionError, TimeoutError):
        if response is None:
            raise web.HTTPGatewayTimeout(text="Transfer interrupted.") from None
        if request.transport:
            request.transport.close()
    finally:
        transfer.cancelled.set()
        state.transfers.pop(identifier, None)
    return response


async def put_chunk(transfer, chunk):
    enqueue = asyncio.create_task(transfer.chunks.put(chunk))
    cancel = asyncio.create_task(transfer.cancelled.wait())
    try:
        done, _ = await asyncio.wait({enqueue, cancel}, return_when=asyncio.FIRST_COMPLETED)
        return enqueue in done
    finally:
        enqueue.cancel()
        cancel.cancel()
        await asyncio.gather(enqueue, cancel, return_exceptions=True)


async def upload(request):
    state = request.app[STATE]
    transfer = state.transfers.get(request.match_info["id"])
    if transfer is None or transfer.device is not state.device or transfer.started:
        raise web.HTTPNotFound()
    length = request.content_length
    name = request.query.get("name", "media")
    if length is None or length < 0 or len(name) > 1024:
        raise web.HTTPBadRequest()
    if transfer.ready.done():
        raise web.HTTPGone()
    transfer.started = True
    transfer.ready.set_result((name, length))
    complete = False
    try:
        remaining = length
        async for chunk in request.content.iter_chunked(CHUNK):
            if not await put_chunk(transfer, chunk):
                raise web.HTTPGone()
            remaining -= len(chunk)
        complete = remaining == 0
    finally:
        if not complete and not transfer.cancelled.is_set():
            await put_chunk(transfer, None)
    if not complete:
        raise web.HTTPBadRequest()
    return web.Response(status=204)


def static(filename):
    async def respond(_request):
        return web.FileResponse(FILES / filename)
    return respond


def create_app(admin_key, burner_key):
    app = web.Application(middlewares=[protect])
    app[STATE] = Relay(admin_key, burner_key)
    app.on_response_prepare.append(headers)
    app.on_shutdown.append(close_burner)
    app.add_routes([
        web.get("/", static("index.html")),
        web.get("/panel.js", static("panel.js")),
        web.get("/panel.css", static("panel.css")),
        web.post("/api/session", session),
        web.get("/api/status", status),
        web.get("/api/events", events),
        web.get("/api/media", media),
        web.get("/api/media/folders", folders),
        web.get("/api/file/{mode}/{item}", forward_file, allow_head=False),
        web.get("/device", device_connection, allow_head=False),
        web.put("/upload/{id}", upload),
    ])
    return app


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO)
    web.run_app(
        create_app(os.environ["ROACH_ADMIN_KEY"], os.environ["ROACH_BURNER_KEY"]),
        host=os.getenv("ROACH_BIND", "127.0.0.1"),
        port=int(os.getenv("ROACH_PORT", "8794")),
        handler_cancellation=True,
        access_log=None,
    )
