import asyncio
import contextlib
import os
import stat
import uuid
from collections.abc import Awaitable, Callable, Mapping
from pathlib import Path
from typing import Any

from ..protocol import (
    MAX_MESSAGE_BYTES,
    ProtocolError,
    decode_message,
    encode_message,
    make_error,
    make_request,
    make_response,
)
from ..transport.android_server import SessionRegistry
from ..transport.android_session import RemoteError
from ..domain.pairing import PairingManager
from ..features.audio import AudioRoutes
from ..features.keybinds import HyprlandKeybinds, audio_command


def get_ipc_socket_path() -> Path:
    custom_path = os.environ.get("ANDROID_LINUX_BRIDGE_SOCKET")
    if custom_path:
        return Path(custom_path).expanduser()

    runtime_directory = os.environ.get("XDG_RUNTIME_DIR")
    if runtime_directory:
        return Path(runtime_directory) / "android-linux-bridge.sock"

    return Path("/tmp") / f"android-linux-bridge-{os.getuid()}.sock"

class IpcStartupError(RuntimeError):
    ...

class IpcRequestError(RuntimeError):
    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code


class IpcServer:
    def __init__(
        self,
        registry: SessionRegistry,
        pairing: PairingManager | None = None,
        socket_path: Path | None = None,
        *,
        audio: AudioRoutes | None = None,
        files=None,
        commands=None,
    ) -> None:
        self.registry = registry
        self.pairing = pairing or PairingManager()
        self.socket_path = socket_path or get_ipc_socket_path()
        self.audio = audio or AudioRoutes()
        self.files = files
        if files is not None:
            files.changed = self.state_changed
        self.keybinds = HyprlandKeybinds(audio_command(self.socket_path))
        self._server: asyncio.Server | None = None
        self._clients: dict[asyncio.Task, asyncio.StreamWriter] = {}
        self._subscribers: set[asyncio.Queue] = set()
        self.registry.on_changed = self.state_changed
        self.pairing.on_changed = self.state_changed
        self._handlers: dict[
            str,
            Callable[[Mapping[str, Any]], Awaitable[Any]],
        ] = {
            "battery.get": self._battery_get,
            "audio.route.list": self._audio_list,
            "audio.route.toggle": self._audio_toggle,
            "keybinds.hyprland": self.keybinds.request,
            "keybinds.audio-command": self._audio_command,
            "system.find_phone": self._find_phone,
            "system.find_phone.stop": self._stop_find_phone,
            "notifications.settings.get": self._notifications_get,
            "notifications.settings.set": self._notifications_set,
            "devices.list": self._devices_list,
            "daemon.status": self._daemon_status,
            "pairing.pending": self._pairing_pending,
            "pairing.respond": self._pairing_respond,
            "pairing.reset": self._pairing_reset,
            "pairing.trusted": self._pairing_trusted,
            "pairing.revoke": self._pairing_revoke,
        }

        if files is not None:
            self._handlers.update({"file.send": self._file_send, "file.accept": files.accept,
                                   "file.cancel": files.cancel})

        if commands is not None:
            self._handlers.update({"command.config.get": commands.read_configuration,
                                   "command.config.set": commands.save_configuration})

    async def _file_send(self, params):
        path, device_id = params.get("path"), params.get("device_id")
        if not isinstance(path, str) or not path or "\0" in path:
            raise IpcRequestError("INVALID_REQUEST", "Expected a file path")
        session = self.registry.active if device_id is None else next(
            (s for s in self.registry.sessions if s.device_id == device_id), None
        )
        return await self.files.send(session, path)

    async def start(self) -> None:
        self.socket_path.parent.mkdir(parents=True, exist_ok=True)
        await self._remove_stale_socket()

        self._server = await asyncio.start_unix_server(
            self._handle_client,
            path=self.socket_path,
            limit=MAX_MESSAGE_BYTES,
        )
        self.socket_path.chmod(0o600)
        print(f"Local IPC listening on {self.socket_path}")

    async def close(self) -> None:
        if self._server is not None:
            self._server.close()
            clients = tuple(self._clients.items())
            for task, writer in clients:
                writer.transport.abort()
                task.cancel()
            if hasattr(self._server, "abort_clients"):
                self._server.abort_clients()
            await asyncio.gather(*(task for task, _ in clients), return_exceptions=True)
            await self._server.wait_closed()
            self._server = None

        with contextlib.suppress(FileNotFoundError):
            if stat.S_ISSOCK(self.socket_path.stat().st_mode):
                self.socket_path.unlink()

    async def _remove_stale_socket(self) -> None:
        try:
            mode = self.socket_path.stat().st_mode
        except FileNotFoundError:
            return

        if not stat.S_ISSOCK(mode):
            raise IpcStartupError(
                f"IPC path exists and is not a socket: "
                f"{self.socket_path}"
            )

        try:
            reader, writer = await asyncio.open_unix_connection(
                self.socket_path
            )
        except (ConnectionError, OSError):
            self.socket_path.unlink()
            return

        del reader
        writer.close()
        await writer.wait_closed()

        raise IpcStartupError(
            "Android Linux Bridge daemon is already running"
        )

    async def _handle_client(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
    ) -> None:
        task = asyncio.current_task()
        self._clients[task] = writer
        try:
            while data := await reader.readline():
                try:
                    message = decode_message(data)
                except ProtocolError:
                    message = {}
                if (message.get("kind") == "request" and message.get("method") == "state.subscribe"
                        and isinstance(message.get("id"), str) and message["id"]):
                    await self._subscribe(reader, writer, message["id"])
                    return
                response = await self._dispatch(data)
                writer.write(encode_message(response))
                await writer.drain()
        except (ConnectionError, BrokenPipeError):
            pass
        finally:
            self._clients.pop(task, None)
            writer.close()
            with contextlib.suppress(ConnectionError):
                await writer.wait_closed()

    def state_changed(self) -> None:
        for queue in self._subscribers:
            if not queue.full():
                queue.put_nowait(None)

    def find_phone_event(self, session, event, data) -> None:
        if event == "find_phone.changed" and type(data.get("ringing")) is bool:
            session.finding_phone = data["ringing"]
            self.state_changed()

    def battery_event(self, session, event, data) -> None:
        if event != "battery.changed":
            return
        level, charging = data.get("level"), data.get("charging")
        if type(level) is not int or not 0 <= level <= 100 or type(charging) is not bool:
            return
        value = {"level": level, "charging": charging}
        if getattr(session, "battery", None) != value:
            session.battery = value
            self.state_changed()

    async def _snapshot(self):
        active = self.registry.active
        return {
            "devices": await self._devices_list({}),
            "battery": getattr(active, "battery", None),
            "pairings": await self._pairing_pending({}),
            "trusted": await self._pairing_trusted({}),
            "files": self.files.snapshot() if self.files else [],
        }

    async def _subscribe(self, reader, writer, request_id):
        queue = asyncio.Queue(maxsize=1)
        self._subscribers.add(queue)
        disconnected = asyncio.create_task(reader.read(1))
        update = None
        try:
            writer.write(encode_message(make_response(request_id, await self._snapshot())))
            await writer.drain()
            while True:
                update = asyncio.create_task(queue.get())
                done, _ = await asyncio.wait({update, disconnected}, return_when=asyncio.FIRST_COMPLETED)
                if disconnected in done:
                    return
                writer.write(encode_message({"kind": "event", "event": "state.changed",
                                             "data": await self._snapshot()}))
                await writer.drain()
        finally:
            self._subscribers.discard(queue)
            tasks = [disconnected] + ([update] if update is not None else [])
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)

    async def _dispatch(self, data: bytes) -> dict[str, Any]:
        try:
            message = decode_message(data)
        except ProtocolError as exception:
            return make_error("invalid", "INVALID_REQUEST", str(exception))

        request_id = message.get("id")
        if not isinstance(request_id, str) or not request_id:
            return make_error("invalid", "INVALID_REQUEST", "Missing request id")

        if message.get("kind") != "request":
            return make_error(
                request_id,
                "INVALID_REQUEST",
                "IPC accepts request messages only",
            )

        method = message.get("method")
        if not isinstance(method, str):
            return make_error(
                request_id,
                "INVALID_REQUEST",
                "Missing request method",
            )

        params = message.get("params", {})
        if not isinstance(params, dict):
            return make_error(
                request_id,
                "INVALID_REQUEST",
                "Request params must be an object",
            )

        handler = self._handlers.get(method)
        if handler is None:
            return make_error(
                request_id,
                "METHOD_NOT_FOUND",
                f"Unknown method: {method}",
            )

        try:
            result = await handler(params)
        except (IpcRequestError, RemoteError) as exception:
            return make_error(request_id, exception.code, str(exception))
        except TimeoutError:
            return make_error(request_id, "REQUEST_FAILED", "The daemon operation timed out")
        except (OSError, RuntimeError) as exception:
            return make_error(request_id, "REQUEST_FAILED", str(exception))

        return make_response(request_id, result)

    async def _audio_list(self, params: Mapping[str, Any]) -> Any:
        return await self.audio.list_phones()

    async def _audio_command(self, params: Mapping[str, Any]) -> Any:
        return {"command": self.keybinds.command}

    async def _audio_toggle(self, params: Mapping[str, Any]) -> Any:
        path = params.get("path")
        address = params.get("address")
        if any(value is not None and not isinstance(value, str) for value in (path, address)):
            raise IpcRequestError("INVALID_REQUEST", "Expected a Bluetooth path or address")
        return {"on_pc": await self.audio.toggle_phone(path, address)}

    async def _stop_find_phone(self, params: Mapping[str, Any]) -> Any:
        return await self._device_request("system.find_phone.stop", params)

    async def _find_phone(self, params: Mapping[str, Any]) -> Any:
        return await self._device_request("system.find_phone", params)

    async def _notifications_get(self, params: Mapping[str, Any]) -> Any:
        return await self._device_request("notifications.settings.get", params)

    async def _notifications_set(self, params: Mapping[str, Any]) -> Any:
        if (
            not isinstance(params.get("package"), str)
            or not params["package"].strip()
            or not isinstance(params.get("enabled"), bool)
        ):
            raise IpcRequestError("INVALID_REQUEST", "Expected package and enabled")
        return await self._device_request("notifications.settings.set", params)

    async def _device_request(
        self, method: str, params: Mapping[str, Any],
    ) -> Any:
        device_id = params.get("device_id")
        if not isinstance(device_id, str) or not device_id:
            raise IpcRequestError("INVALID_REQUEST", "Expected device_id")
        session = next(
            (s for s in reversed(self.registry.sessions) if s.device_id == device_id),
            None,
        )
        if session is None:
            raise IpcRequestError("NO_DEVICE", "Android device is disconnected")
        return await session.request(
            method,
            {k: v for k, v in params.items() if k != "device_id"},
            timeout=4.0,
        )

    async def _battery_get(self, params: Mapping[str, Any]) -> Any:
        del params
        session = self.registry.active
        if session is None:
            raise IpcRequestError(
                "NO_DEVICE",
                "No Android device connected",
            )

        return getattr(session, "battery", None)

    async def _devices_list(
        self,
        params: Mapping[str, Any],
    ) -> list[dict[str, Any]]:
        del params
        active = self.registry.active
        return [
            {
                "host": str(session.address[0]),
                "port": int(session.address[1]),
                "device_id": session.device_id,
                "model": session.model,
                "transport": session.transport,
                "active": session is active,
                "finding_phone": getattr(session, "finding_phone", False),
            }
            for session in self.registry.sessions
        ]

    async def _daemon_status(
        self,
        params: Mapping[str, Any],
    ) -> dict[str, Any]:
        del params
        return {
            "running": True,
            "connected_devices": len(self.registry.sessions),
        }

    async def _pairing_pending(
        self, params: Mapping[str, Any],
    ) -> list[dict[str, str | None]]:
        del params
        return [
            {
                "id": request.id,
                "model": request.model,
                "address": request.address,
                "fingerprint": request.fingerprint,
                "bluetooth_passkey": request.bluetooth_passkey,
            }
            for request in self.pairing.pending()
        ]

    async def _pairing_respond(self, params: Mapping[str, Any]) -> dict[str, bool]:
        request_id = params.get("id")
        accepted = params.get("accepted")
        if not isinstance(request_id, str) or not isinstance(accepted, bool):
            raise IpcRequestError(
                "INVALID_REQUEST", "Pairing response requires id and accepted"
            )
        if not self.pairing.respond(request_id, accepted):
            raise IpcRequestError("NOT_FOUND", "Pairing request is no longer pending")
        return {"ok": True}

    async def _pairing_reset(self, params: Mapping[str, Any]) -> dict[str, bool]:
        del params
        self.pairing.cancel_pending()
        self.pairing.trusted_devices.reset()
        self.state_changed()
        for session in self.registry.sessions:
            await session.close()
        return {"ok": True}

    async def _pairing_trusted(
        self, params: Mapping[str, Any],
    ) -> list[dict[str, str]]:
        del params
        return [
            {"device_id": device.device_id, "model": device.model}
            for device in self.pairing.trusted_devices.list()
        ]

    async def _pairing_revoke(self, params: Mapping[str, Any]) -> dict[str, bool]:
        device_id = params.get("device_id")
        if not isinstance(device_id, str) or not device_id:
            raise IpcRequestError("INVALID_REQUEST", "Revoke requires a device id")
        self.pairing.cancel_pending(device_id)
        if not self.pairing.trusted_devices.revoke(device_id):
            raise IpcRequestError("NOT_FOUND", "Trusted device was not found")
        self.state_changed()
        for session in self.registry.sessions:
            if session.device_id == device_id:
                await session.close()
        return {"ok": True}


class IpcClient:
    def __init__(self, socket_path: Path | None = None) -> None:
        self.socket_path = socket_path or get_ipc_socket_path()
        self._reader: asyncio.StreamReader | None = None
        self._writer: asyncio.StreamWriter | None = None
        self._request_lock = asyncio.Lock()

    async def connect(self) -> None:
        self._reader, self._writer = await asyncio.open_unix_connection(
            self.socket_path, limit=MAX_MESSAGE_BYTES
        )

    async def close(self) -> None:
        if self._writer is None:
            return

        self._writer.close()
        with contextlib.suppress(ConnectionError):
            await self._writer.wait_closed()
        self._reader = None
        self._writer = None

    async def request(
        self,
        method: str,
        params: Mapping[str, Any] | None = None,
        *,
        timeout: float = 5.0,
    ) -> Any:
        reader = self._reader
        writer = self._writer
        if reader is None or writer is None:
            raise ConnectionError("CLI is not connected to the daemon")

        async with self._request_lock:
            request_id = uuid.uuid4().hex

            async def exchange() -> bytes:
                writer.write(
                    encode_message(
                        make_request(request_id, method, params)
                    )
                )
                await writer.drain()
                return await reader.readline()

            try:
                data = await asyncio.wait_for(exchange(), timeout)
            except TimeoutError:
                await self.close()
                raise ConnectionError(
                    f"Daemon did not respond within {timeout:g} seconds"
                ) from None

            if not data:
                raise ConnectionError("Daemon closed the IPC connection")

            message = decode_message(data)
            if message.get("kind") != "response":
                raise ProtocolError("Daemon returned a non-response message")
            if message.get("id") != request_id:
                raise ProtocolError("Daemon returned a mismatched response id")

            error = message.get("error")
            if isinstance(error, dict):
                raise IpcRequestError(
                    str(error.get("code", "IPC_ERROR")),
                    str(error.get("message", "Unknown daemon error")),
                )

            if "result" not in message:
                raise ProtocolError("Daemon response has no result or error")

            return message["result"]
