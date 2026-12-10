import asyncio
import json
import unittest

from aiohttp.test_utils import TestClient, TestServer

from server import create_app

DEVICE = {"Authorization": "Bearer test-burner"}


class RelayTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        app = create_app("test-admin", "test-burner")
        self.client = TestClient(TestServer(app, handler_cancellation=True))
        await self.client.start_server()

    async def asyncTearDown(self):
        await self.client.close()

    async def admin(self):
        response = await self.client.post("/api/session", headers={"Authorization": "Bearer test-admin"})
        self.assertEqual(response.status, 204)
        self.assertTrue(response.cookies["roach_admin"]["secure"])
        return {"Cookie": "roach_admin=" + response.cookies["roach_admin"].value}

    async def next_event(self, response):
        line = await asyncio.wait_for(response.content.readline(), 2)
        self.assertTrue(line.startswith(b"data: "))
        self.assertEqual(await response.content.readline(), b"\n")
        return json.loads(line[6:])

    async def test_access_and_live_notifications(self):
        response = await self.client.get("/api/status")
        self.assertEqual(response.status, 401)
        response = await self.client.get("/device", headers={"Authorization": "Bearer test-admin"})
        self.assertEqual(response.status, 401)
        headers = await self.admin()
        event_stream = await self.client.get("/api/events", headers=headers)
        self.assertEqual(await self.next_event(event_stream), {"type": "status", "connected": False})
        async with self.client.ws_connect("/device", headers=DEVICE) as burner:
            self.assertTrue((await self.next_event(event_stream))["connected"])
            await burner.send_json({
                "type": "notification", "app": "Test app", "title": "New alert", "text": "Hello", "time": 5
            })
            self.assertEqual((await self.next_event(event_stream))["text"], "Hello")
        self.assertFalse((await self.next_event(event_stream))["connected"])
        event_stream.close()
        response = await self.client.get("/api/media", headers=headers)
        self.assertEqual(response.status, 503)

    async def test_notifications_restore_on_open_and_update_live(self):
        headers = await self.admin()
        item = {"id": "active-1", "app": "Test app", "title": "Already there", "time": 1000}
        async with self.client.ws_connect("/device", headers=DEVICE) as burner:
            stream = await self.client.get("/api/events", headers=headers)
            self.assertTrue((await self.next_event(stream))["connected"])
            await burner.send_json({"type": "notification_snapshot", "ready": True, "items": [item]})
            first = await self.next_event(stream)
            self.assertTrue(first["ready"])
            self.assertEqual(first["items"][0]["title"], "Already there")

            reopened = await self.client.get("/api/events", headers=headers)
            self.assertTrue((await self.next_event(reopened))["connected"])
            self.assertEqual(await self.next_event(reopened), first)
            await burner.send_json({"type": "notification", **item, "title": "Updated"})
            self.assertEqual((await self.next_event(reopened))["title"], "Updated")
            await burner.send_json({"type": "notification_removed", "id": item["id"]})
            self.assertEqual(
                await self.next_event(reopened), {"type": "notification_removed", "id": item["id"]}
            )
            await burner.send_json({"type": "notification_snapshot", "ready": False, "items": []})
            self.assertEqual(
                await self.next_event(reopened),
                {"type": "notification_snapshot", "ready": False, "items": []},
            )
            reopened.close()
            stream.close()

    async def test_legacy_notifications_received_before_opening_panel(self):
        headers = await self.admin()
        async with self.client.ws_connect("/device", headers=DEVICE) as burner:
            # Use the first subscription as a barrier so the relay has consumed the alert.
            stream = await self.client.get("/api/events", headers=headers)
            await self.next_event(stream)
            await burner.send_json({"type": "notification", "app": "Old APK", "text": "Present"})
            self.assertEqual((await self.next_event(stream))["text"], "Present")
            stream.close()
            reopened = await self.client.get("/api/events", headers=headers)
            await self.next_event(reopened)
            snapshot = await self.next_event(reopened)
            self.assertIsNone(snapshot["ready"])
            self.assertEqual(snapshot["items"][0]["text"], "Present")
            reopened.close()
        offline = await self.client.get("/api/events", headers=headers)
        self.assertFalse((await self.next_event(offline))["connected"])
        offline.close()

    async def test_folder_index_and_filtered_listing(self):
        headers = await self.admin()
        async with self.client.ws_connect("/device", headers=DEVICE) as burner:
            request = asyncio.create_task(self.client.get("/api/media/folders", headers=headers))
            message = await burner.receive_json(timeout=2)
            self.assertEqual(message["type"], "folders")
            paths = ["DCIM/Camera", "Download", "Pictures/Shared"]
            await burner.send_json({"type": "folders", "id": message["id"], "folders": paths})
            self.assertEqual(await (await request).json(), {"folders": paths})

            request = asyncio.create_task(self.client.get(
                "/api/media", headers=headers, params={"folder": paths[-1]}
            ))
            message = await burner.receive_json(timeout=2)
            self.assertEqual((message["type"], message["page"], message["folder"]),
                             ("list", 0, "Pictures/Shared"))
            await burner.send_json({
                "type": "list", "id": message["id"], "items": [], "more": False, "folderIndex": True
            })
            self.assertEqual(await (await request).json(), {"items": [], "more": False, "folderIndex": True})

    async def test_server_shutdown_uses_restart_close_code(self):
        async with self.client.ws_connect("/device", headers=DEVICE) as burner:
            shutdown = asyncio.create_task(self.client.server.app.shutdown())
            message = await burner.receive(timeout=2)
            self.assertEqual(message.data, 1012)
            await asyncio.wait_for(shutdown, 2)

    async def test_media_and_streaming_download(self):
        headers = await self.admin()
        async with self.client.ws_connect("/device", headers=DEVICE) as burner:
            request = asyncio.create_task(self.client.get("/api/media?page=2", headers=headers))
            listing = await burner.receive_json(timeout=2)
            self.assertEqual((listing["type"], listing["page"]), ("list", 2))
            items = [{"id": "external_primary:7", "name": "film.mp4", "folder": "Movies", "video": True}]
            await burner.send_json({"type": "list", "id": listing["id"], "items": items, "more": True})
            response = await request
            self.assertEqual(await response.json(), {"items": items, "more": True})

            for mode, data in [("thumb", b"thumbnail"), ("download", b"0123456789" * 100_000)]:
                request = asyncio.create_task(
                    self.client.get("/api/file/" + mode + "/external_primary:7", headers=headers)
                )
                transfer = await burner.receive_json(timeout=2)
                self.assertEqual((transfer["type"], transfer["item"]), (mode, "external_primary:7"))
                upload = asyncio.create_task(
                    self.client.put("/upload/" + transfer["id"], headers=DEVICE,
                                    params={"name": "clip.mp4"}, data=data)
                )
                response = await request
                self.assertEqual(response.status, 200)
                self.assertEqual(await response.read(), data)
                self.assertEqual((await upload).status, 204)
                if mode == "download":
                    self.assertIn("clip.mp4", response.headers["Content-Disposition"])
                else:
                    self.assertEqual(response.content_type, "image/jpeg")
