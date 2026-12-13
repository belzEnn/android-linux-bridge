import asyncio
import contextlib
import hashlib
import os
import re
import secrets
import shutil
import stat
import tempfile
import time
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import BinaryIO

MAX_SIZE = 8 * 1024**3
CHUNK = 256 * 1024
OFFER_TIMEOUT = 300
TOKEN_TIMEOUT = 60
IO_TIMEOUT = 30
ACTIVE_STATES = {"offered", "waiting", "streaming", "verifying"}


class FileError(RuntimeError):
    pass


def basename(value):
    if not isinstance(value, str):
        raise FileError("Expected a file name")
    name = value.replace("\\", "/").rsplit("/", 1)[-1]
    if not name.strip() or name in {".", ".."} or "\0" in name or len(os.fsencode(name)) > 255:
        raise FileError("Invalid file name")
    return name


def open_source(path):
    fd = os.open(path, os.O_RDONLY | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as source:
        info = os.fstat(source.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_size > MAX_SIZE:
            raise FileError("Choose a regular file no larger than 8 GiB")
        digest = hashlib.sha256()
        size = 0
        while chunk := source.read(CHUNK):
            size += len(chunk)
            if size > MAX_SIZE:
                raise FileError("File exceeds 8 GiB")
            digest.update(chunk)
        if size != info.st_size:
            raise FileError("Source changed while hashing")
        source.seek(0)
        return os.dup(source.fileno()), size, digest.hexdigest()


def publish(temp, destination, name):
    stem, extension = os.path.splitext(name)
    for index in range(1000):
        candidate = destination / (name if index == 0 else f"{stem[:50]} ({index}){extension[:30]}")
        try:
            os.link(temp, candidate)
            return
        except FileExistsError:
            continue
    raise FileError("Too many files with the same name")


@dataclass(eq=False)
class Transfer:
    id: str
    session: object
    name: str
    size: int
    sha256: str
    direction: str
    source: BinaryIO | None = None
    state: str = "offered"
    offset: int = 0
    error: str | None = None
    token: str | None = None
    timer: asyncio.TimerHandle | None = None
    writer: asyncio.StreamWriter | None = None
    destination: Path | None = None


class FileTransfers:
    def __init__(self, destination=None):
        self.destination = destination
        self.transfers: dict[str, Transfer] = {}
        self.changed = lambda: None

    def snapshot(self):
        return [
            dict(transfer_id=t.id, name=t.name, size=t.size, direction=t.direction,
                 state=t.state, bytes=t.offset, error=t.error)
            for t in self.transfers.values()
        ]

    def _check_session(self, session):
        if session is None or session.transport != "wifi" or not session.connected:
            raise FileError("File transfer requires a Wi-Fi connection")

    def _add(self, transfer):
        if transfer.id in self.transfers:
            raise FileError("Transfer ID already exists")
        if sum(t.state in ACTIVE_STATES for t in self.transfers.values()) >= 32:
            raise FileError("Too many pending transfers")
        while len(self.transfers) >= 64:
            finished = next(t for t in self.transfers.values() if t.state not in ACTIVE_STATES)
            del self.transfers[finished.id]
        self.transfers[transfer.id] = transfer
        self._expire_after(transfer, OFFER_TIMEOUT)
        self.changed()

    def _expire_after(self, transfer, seconds):
        if transfer.timer:
            transfer.timer.cancel()
        transfer.timer = asyncio.get_running_loop().call_later(
            seconds, self._finish, transfer, "failed", "Transfer timed out"
        )

    def _get(self, params, session=None):
        transfer_id = params.get("transfer_id")
        transfer = self.transfers.get(transfer_id) if isinstance(transfer_id, str) else None
        if transfer is None or (session is not None and transfer.session is not session):
            raise FileError("Unknown transfer")
        return transfer

    def _finish(self, transfer, state, error=None):
        if transfer.state not in ACTIVE_STATES:
            return
        transfer.state, transfer.error, transfer.token = state, error, None
        if transfer.timer:
            transfer.timer.cancel()
        if transfer.writer and state != "done":
            transfer.writer.transport.abort()
        if transfer.source:
            transfer.source.close()
            transfer.source = None
        self.changed()

    async def send(self, session, path):
        self._check_session(session)
        name = basename(Path(path).name)
        # Own the descriptor before the first suspension following the hash.
        hashing = asyncio.create_task(asyncio.to_thread(open_source, path))
        try:
            fd, size, digest = await asyncio.shield(hashing)
        except asyncio.CancelledError:
            def close_source(task):
                if not task.cancelled() and task.exception() is None:
                    os.close(task.result()[0])
            hashing.add_done_callback(close_source)
            raise
        transfer = Transfer(uuid.uuid4().hex, session, name, size, digest, "send", os.fdopen(fd, "rb"))
        try:
            self._check_session(session)
            self._add(transfer)
            await session.request("file.offer", {
                "transfer_id": transfer.id, "name": name, "size": size, "sha256": digest,
            })
        except BaseException:
            self._finish(transfer, "failed", "Offer could not be sent")
            raise
        return {"transfer_id": transfer.id}

    async def accept(self, params):
        transfer = self._get(params)
        if transfer.direction != "receive" or transfer.state != "offered":
            raise FileError("No incoming offer to accept")
        self._check_session(transfer.session)
        destination = self.destination or Path(os.environ.get("XDG_DOWNLOAD_DIR", Path.home() / "Downloads"))
        destination.mkdir(parents=True, exist_ok=True)
        reserved = sum(t.size - t.offset for t in self.transfers.values()
                       if t.destination == destination and t.state in {"waiting", "streaming"})
        if shutil.disk_usage(destination).free < transfer.size + reserved:
            raise FileError("Not enough free disk space")
        transfer.destination = destination
        self._authorize(transfer, secrets.token_urlsafe(32))
        try:
            await transfer.session.request("file.accept", {
                "transfer_id": transfer.id, "stream_token": transfer.token,
            })
        except BaseException:
            self._finish(transfer, "failed", "Could not accept the offer")
            raise
        return {"ok": True}

    async def cancel(self, params):
        transfer = self._get(params)
        self._finish(transfer, "cancelled")
        with contextlib.suppress(RuntimeError, OSError, TimeoutError):
            await transfer.session.request("file.cancel", {"transfer_id": transfer.id}, timeout=3)
        return {"ok": True}

    def _authorize(self, transfer, token):
        transfer.token = token
        transfer.state = "waiting"
        self._expire_after(transfer, TOKEN_TIMEOUT)
        self.changed()

    async def request(self, session, method, params):
        self._check_session(session)
        if method == "file.offer":
            transfer_id, size, digest = (params.get(key) for key in ("transfer_id", "size", "sha256"))
            if not isinstance(transfer_id, str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", transfer_id):
                raise FileError("Invalid transfer ID")
            if type(size) is not int or not 0 <= size <= MAX_SIZE:
                raise FileError("Invalid file size")
            if not isinstance(digest, str) or not re.fullmatch(r"[a-fA-F0-9]{64}", digest):
                raise FileError("Invalid SHA-256")
            self._add(Transfer(transfer_id, session, basename(params.get("name")), size, digest.lower(), "receive"))
            return {"queued": True}

        transfer = self._get(params, session)
        if method == "file.accept":
            token = params.get("stream_token")
            if transfer.direction != "send" or transfer.state != "offered":
                raise FileError("No outgoing offer to accept")
            if not isinstance(token, str) or not re.fullmatch(r"[A-Za-z0-9_-]{32,128}", token):
                raise FileError("Invalid stream token")
            self._authorize(transfer, token)
        elif method == "file.cancel":
            self._finish(transfer, "cancelled")
        elif method == "file.done":
            ok = params.get("ok")
            if transfer.direction != "send" or transfer.state not in {"streaming", "verifying"} or type(ok) is not bool:
                raise FileError("Unexpected completion")
            if ok and transfer.offset != transfer.size:
                raise FileError("Transfer is incomplete")
            self._finish(transfer, "done" if ok else "failed", None if ok else "Phone could not save or verify the file")
        else:
            raise FileError("Unknown file method")
        return {"ok": True}

    def claim(self, session, params, writer):
        self._check_session(session)
        transfer = self._get(params, session)
        token = params.get("stream_token")
        if (transfer.state != "waiting" or transfer.token is None or not isinstance(token, str)
                or not token.isascii() or not secrets.compare_digest(transfer.token, token)):
            raise FileError("Invalid or expired stream token")
        transfer.token = None
        transfer.state = "streaming"
        transfer.writer = writer
        transfer.timer.cancel()
        self.changed()
        return transfer

    async def stream(self, transfer, reader, writer):
        last_update = 0.0

        def progress(count):
            nonlocal last_update
            transfer.offset += count
            now = time.monotonic()
            if now - last_update >= 0.2:
                last_update = now
                self.changed()

        try:
            if transfer.direction == "send":
                while transfer.offset < transfer.size:
                    if transfer.state != "streaming":
                        return
                    chunk = transfer.source.read(min(CHUNK, transfer.size - transfer.offset))
                    if not chunk:
                        raise FileError("Source file changed")
                    writer.write(chunk)
                    progress(len(chunk))
                    await asyncio.wait_for(writer.drain(), IO_TIMEOUT)
                if transfer.state == "streaming":
                    transfer.state = "verifying"
                    self._expire_after(transfer, IO_TIMEOUT)
                    self.changed()
                return

            temp = None
            try:
                digest = hashlib.sha256()
                with tempfile.NamedTemporaryFile(dir=transfer.destination, prefix=".bridge-", delete=False) as sink:
                    temp = sink.name
                    while transfer.offset < transfer.size:
                        chunk = await asyncio.wait_for(reader.readexactly(
                            min(CHUNK, transfer.size - transfer.offset)), IO_TIMEOUT)
                        if transfer.state != "streaming":
                            return
                        sink.write(chunk)
                        digest.update(chunk)
                        progress(len(chunk))
                if digest.hexdigest() != transfer.sha256:
                    raise FileError("SHA-256 mismatch")
                publish(temp, transfer.destination, transfer.name)
            finally:
                if temp:
                    os.unlink(temp)
            self._finish(transfer, "done")
        except asyncio.CancelledError:
            self._finish(transfer, "cancelled")
            raise
        except (OSError, EOFError, RuntimeError) as error:
            self._finish(transfer, "failed", str(error) or "Stream timed out")
        finally:
            transfer.writer = None
        if transfer.state in {"done", "failed"}:
            with contextlib.suppress(RuntimeError, OSError):
                await transfer.session.request("file.done", {
                    "transfer_id": transfer.id, "ok": transfer.state == "done", "error": transfer.error,
                })

    def disconnected(self, session):
        for transfer in self.transfers.values():
            if transfer.session is session:
                self._finish(transfer, "failed", "Phone disconnected")
