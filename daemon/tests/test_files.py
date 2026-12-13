import asyncio
import hashlib
import tempfile
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, Mock

from daemon.features.files import CHUNK, FileError, FileTransfers


class FileTransfersTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name)
        self.files = FileTransfers(self.path)
        self.session = Mock(transport="wifi", connected=True, request=AsyncMock())
        self.writer = Mock(drain=AsyncMock())
        self.contents = b"x" * CHUNK + b"last chunk"
        self.digest = hashlib.sha256(self.contents).hexdigest()

    async def receive(self, contents, outcome):
        await self.files.request(self.session, "file.offer", {
            "transfer_id": "incoming", "name": "../test.bin",
            "size": len(self.contents), "sha256": self.digest,
        })
        await self.files.accept({"transfer_id": "incoming"})
        params = self.session.request.await_args.args[1]
        with self.assertRaises(FileError):
            self.files.claim(Mock(transport="wifi", connected=True), params, self.writer)
        transfer = self.files.claim(self.session, params, self.writer)
        with self.assertRaises(FileError):
            self.files.claim(self.session, params, self.writer)
        reader = asyncio.StreamReader()
        reader.feed_data(contents)
        reader.feed_eof()
        await self.files.stream(transfer, reader, self.writer)
        self.assertEqual(transfer.state, outcome)
        self.assertEqual(list(self.path.glob(".bridge-*")), [])

    async def test_hash_and_no_overwrite(self):
        (self.path / "test.bin").write_bytes(b"existing")
        await self.receive(self.contents, "done")
        self.assertEqual((self.path / "test.bin").read_bytes(), b"existing")
        self.assertEqual((self.path / "test (1).bin").read_bytes(), self.contents)

    async def test_bad_hash_cleans_up(self):
        await self.receive(b"y" * len(self.contents), "failed")
        self.assertEqual(list(self.path.iterdir()), [])

    async def test_eof_cleans_up(self):
        await self.receive(self.contents[:CHUNK], "failed")
        self.assertEqual(list(self.path.iterdir()), [])

    async def test_cancel_cleans_up(self):
        self.contents += b"more"
        await self.files.request(self.session, "file.offer", {
            "transfer_id": "cancel", "name": "test.bin",
            "size": len(self.contents), "sha256": self.digest,
        })
        await self.files.accept({"transfer_id": "cancel"})
        params = self.session.request.await_args.args[1]
        transfer = self.files.claim(self.session, params, self.writer)
        reader = asyncio.StreamReader()
        reader.feed_data(self.contents[:CHUNK])
        task = asyncio.create_task(self.files.stream(transfer, reader, self.writer))
        while transfer.offset < CHUNK:
            await asyncio.sleep(0)
        await self.files.cancel(params)
        reader.feed_eof()
        await task
        self.assertEqual(transfer.state, "cancelled")
        self.assertEqual(list(self.path.iterdir()), [])

    async def test_send_chunks(self):
        source = self.path / "source.bin"
        source.write_bytes(self.contents)
        params = await self.files.send(self.session, str(source))
        params["stream_token"] = "a" * 32
        await self.files.request(self.session, "file.accept", params)
        transfer = self.files.claim(self.session, params, self.writer)
        await self.files.stream(transfer, None, self.writer)
        self.assertEqual([call.args[0] for call in self.writer.write.call_args_list],
                         [self.contents[:CHUNK], self.contents[CHUNK:]])
        await self.files.request(self.session, "file.done", {**params, "ok": True})
        self.assertEqual(transfer.state, "done")
