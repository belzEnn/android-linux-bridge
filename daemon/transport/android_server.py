import asyncio
import contextlib
import ssl
from collections.abc import Awaitable, Callable
from .tls import server_identity

from .android_session import AndroidSession, RequestError
from ..features.files import FileError, FileTransfers
from ..domain.pairing import PairingManager
from ..protocol import MAX_MESSAGE_BYTES, ProtocolError, decode_message, encode_message, make_error, make_response


class SessionRegistry:
    def __init__(self) -> None:
        self._sessions: list[AndroidSession] = []
        self.on_changed = lambda: None

    @property
    def sessions(self) -> tuple[AndroidSession, ...]:
        return tuple(session for session in self._sessions if session.connected)

    @property
    def active(self) -> AndroidSession | None:
        sessions = self.sessions
        return sessions[-1] if sessions else None

    def add(self, session: AndroidSession) -> AndroidSession | None:
        previous = next((current for current in self._sessions if current.device_id == session.device_id), None)
        if previous is not None:
            self._sessions.remove(previous)
        self._sessions.append(session)
        self.on_changed()
        return previous

    def remove(self, session: AndroidSession) -> None:
        if session in self._sessions:
            self._sessions.remove(session)
            self.on_changed()


class DaemonServer:
    def __init__(self, host: str = "0.0.0.0", port: int = 4242) -> None:
        self.host = host
        self.port = port
        self.registry = SessionRegistry()
        self.on_event = None
        self.request_handlers = {}
        self.on_disconnected = lambda session: None
        self.files = FileTransfers()
        self.bluetooth_address = None
        self.pairing = PairingManager()
        self.tls_context: ssl.SSLContext | None = None
        self._server: asyncio.Server | None = None
        self._clients: set[asyncio.Task] = set()
        self._writers: set[asyncio.StreamWriter] = set()

    async def start(self) -> None:
        self.tls_context, self.pairing.fingerprint = server_identity()
        self._server = await asyncio.start_server(
            self._handle_client,
            host=self.host,
            port=self.port,
            limit=MAX_MESSAGE_BYTES,
            ssl=self.tls_context,
            ssl_handshake_timeout=10.0,
            ssl_shutdown_timeout=3.0,
        )
        print(f"Daemon listening on {self.host}:{self.port}")

    async def close(self) -> None:
        if self._server is None:
            return

        self._server.close()
        clients = tuple(self._clients)
        for writer in tuple(self._writers):
            writer.transport.abort()
        if hasattr(self._server, "abort_clients"):
            self._server.abort_clients()
        for task in clients:
            task.cancel()
        await asyncio.gather(*clients, return_exceptions=True)
        await self._server.wait_closed()
        self._server = None

    async def _handle_client(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
    ) -> None:
        task = asyncio.current_task()
        self._clients.add(task)
        self._writers.add(writer)
        try:
            await self._run_client(reader, writer)
        finally:
            self._clients.discard(task)
            self._writers.discard(writer)
            writer.close()
            with contextlib.suppress(ConnectionError):
                await writer.wait_closed()

    async def bluetooth_client(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        await self._run_client(reader, writer, transport="bluetooth")

    async def bluetooth_audio_client(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
        toggle: Callable[[], Awaitable[bool]],
    ) -> None:
        if await self._pair_client(reader, writer, trusted_only=True) is None:
            return

        data = await asyncio.wait_for(reader.readline(), 5.0)
        if not data:
            return
        request = decode_message(data)
        request_id = request.get("id")
        if not isinstance(request_id, str) or not request_id:
            raise ProtocolError("Audio request has no id")
        if request.get("kind") != "request" or request.get("method") != "audio.route.toggle":
            response = make_error(request_id, "METHOD_NOT_FOUND", "Expected audio.route.toggle")
        else:
            try:
                on_pc = await asyncio.wait_for(toggle(), 10.0)
                response = make_response(request_id, {"on_pc": on_pc})
            except TimeoutError:
                response = make_error(request_id, "AUDIO_TIMEOUT", "Bluetooth audio switching timed out")
            except (OSError, RuntimeError) as exception:
                response = make_error(request_id, "AUDIO_FAILED", str(exception))
        writer.write(encode_message(response))
        await writer.drain()

    async def _run_client(
        self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter, *, transport: str = "wifi"
    ) -> None:
        identity = await self._pair_client(reader, writer, trusted_only=transport == "bluetooth")
        if identity is None:
            writer.close()
            with contextlib.suppress(ConnectionError):
                await writer.wait_closed()
            return

        device_id, model, channel = identity
        if channel == "file":
            await self._file_client(device_id, reader, writer)
            return
        session = AndroidSession(reader, writer, device_id, model, self.on_event,
                                 transport=transport, on_request=self._request)
        previous = self.registry.add(session)
        print(f"Android connected via {transport}: {session.address}")

        # The authenticated replacement can serve requests while the old TLS socket drains.
        closing_previous = asyncio.create_task(previous.close()) if previous is not None else None
        try:
            await session.run()
        except ConnectionError as exception:
            print(f"Connection error from {session.address}: {exception}")
        finally:
            self.registry.remove(session)
            self.files.disconnected(session)
            self.on_disconnected(session)
            await session.close()
            if closing_previous is not None:
                await asyncio.gather(closing_previous, return_exceptions=True)
            print(f"Android disconnected from {transport}: {session.address}")

    async def _request(self, session, method, params):
        if session not in self.registry.sessions:
            raise RequestError("NO_SESSION", "Session has been replaced")
        if method.startswith("file."):
            return await self.files.request(session, method, params)
        if handler := self.request_handlers.get(method):
            return await handler(session, method, params)
        raise RequestError("METHOD_NOT_FOUND", "Unknown method")

    async def _file_client(self, device_id, reader, writer):
        session = next((s for s in self.registry.sessions if s.device_id == device_id), None)
        transfer = None
        request_id = "invalid"
        try:
            request = decode_message(await asyncio.wait_for(reader.readline(), 5))
            if isinstance(request.get("id"), str):
                request_id = request["id"]
            if (request.get("kind") != "request" or request.get("method") != "file.stream"
                    or not isinstance(request.get("params"), dict)):
                raise FileError("Expected file.stream")
            transfer = self.files.claim(session, request["params"], writer)
            writer.write(encode_message(make_response(request_id, {"ready": True})))
            await self.files.stream(transfer, reader, writer)
        except (FileError, OSError, ValueError) as error:
            if transfer is None and not writer.is_closing():
                writer.write(encode_message(make_error(request_id, "FILE_STREAM_FAILED", str(error))))
                with contextlib.suppress(OSError):
                    await writer.drain()

    async def _pair_client(
        self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter, *, trusted_only: bool = False
    ) -> tuple[str, str, str] | None:
        address = writer.get_extra_info("peername")
        try:
            data = await asyncio.wait_for(reader.readline(), 15.0)
            message = decode_message(data)
            params = message.get("params")
            if message.get("kind") != "request" or message.get("method") != "pairing.request":
                raise ProtocolError("First message must be pairing.request")
            if not isinstance(params, dict):
                raise ProtocolError("Pairing params must be an object")
            device_id, model = params.get("device_id"), params.get("model")
            token = params.get("pairing_token")
            channel = params.get("channel", "session")
            if channel != "session" and (channel != "file" or trusted_only):
                raise ProtocolError("Invalid pairing channel")
            if channel == "file":
                trusted_only = True
            if not isinstance(device_id, str) or not device_id or not isinstance(model, str) or not model:
                raise ProtocolError("Pairing request has invalid device data")
            request_id = message.get("id")
            if not isinstance(request_id, str):
                raise ProtocolError("Pairing request has no id")
            authenticated = self.pairing.authenticate(
                device_id, token if isinstance(token, str) else None
            )
            if authenticated:
                response = make_response(request_id, {"accepted": True})
            else:
                if trusted_only or token is not None:
                    response = make_error(request_id, "PAIRING_REJECTED", "Pairing expired or revoked; forget this computer and pair again")
                else:
                    # Both approvals belong to this connection; never issue a token on disconnect.
                    writer.write(encode_message(make_response(request_id, {"confirmation_required": True})))
                    await writer.drain()
                    approval = asyncio.create_task(self.pairing.request(device_id, model, str(address[0])))
                    try:
                        confirmation = decode_message(await asyncio.wait_for(reader.readline(), 60.0))
                        if (confirmation.get("method") != "pairing.confirm" or
                                confirmation.get("kind") != "request" or
                                confirmation.get("id") != "confirm" or
                                confirmation.get("params") != {"accepted": True}):
                            raise ProtocolError("Phone did not confirm fingerprint")
                        # Watch for disconnect while the desktop approval is pending.
                        disconnected = asyncio.create_task(reader.read(1))
                        try:
                            done, _ = await asyncio.wait({approval, disconnected}, return_when=asyncio.FIRST_COMPLETED)
                            authenticated = disconnected not in done and await approval
                        finally:
                            disconnected.cancel()
                            await asyncio.gather(disconnected, return_exceptions=True)
                        response = (make_response("confirm", {"accepted": True,
                            "pairing_token": self.pairing.trusted_devices.issue_token(device_id, model)})
                            if authenticated else make_error("confirm", "PAIRING_REJECTED", "Connection was not approved"))
                    finally:
                        approval.cancel()
                        await asyncio.gather(approval, return_exceptions=True)
            result = response.get("result")
            if authenticated and not trusted_only and isinstance(result, dict):
                result["periodic_heartbeat"] = True
                if self.bluetooth_address:
                    result["bluetooth_address"] = self.bluetooth_address
            writer.write(encode_message(response))
            await writer.drain()
            return (device_id, model, channel) if authenticated else None
        except (TimeoutError, ProtocolError, ConnectionError, ValueError) as exception:
            print(f"Pairing failed from {address}: {exception}")
            return None

    async def probe_client(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        identity = await self._pair_client(reader, writer, trusted_only=True)
        if identity is None:
            return

        # A probe must never take over the working phone session.
        session = AndroidSession(reader, writer, *identity[:2])
        receive = asyncio.create_task(session.receive_loop())
        try:
            result = await session.request("system.ping", timeout=5.0)
            if not isinstance(result, dict) or result.get("pong") is not True:
                raise ProtocolError("Invalid Bluetooth ping response")
            print("Bluetooth probe: authenticated system.ping succeeded", flush=True)
        finally:
            receive.cancel()
            await asyncio.gather(receive, return_exceptions=True)
