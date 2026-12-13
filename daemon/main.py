import argparse
import asyncio
import logging
import os
import signal
import sys

from .features.notifications import NotificationDispatcher
from .features.clipboard import ClipboardSync
from .api.ipc import IpcClient, IpcServer, IpcStartupError
from .features.audio import AudioRoutes
from .features.calls import CallPause
from .features.ble_experiment import experiment_code, sample_rssi
from .features.commands import CustomCommands
from .features.media import METHODS as MEDIA_METHODS, MediaPlayers
from .protocol import ProtocolError
from .transport.android_server import DaemonServer
from .transport.bluetooth import BluetoothProfile
from .transport.discovery import MdnsAdvertisement


async def _safe_close(name: str, close_coro, timeout: float = 3.0) -> None:
    try:
        await asyncio.wait_for(close_coro, timeout)
    except asyncio.TimeoutError:
        logging.getLogger(__name__).warning("%s close timed out", name)
    except Exception:
        logging.getLogger(__name__).exception("%s close failed", name)


async def main() -> None:
    server = DaemonServer()
    notifications = NotificationDispatcher()
    clipboard = ClipboardSync(server.registry)
    advertisement = MdnsAdvertisement(server.port)
    audio = AudioRoutes()

    async def broadcast(event, state):
        await asyncio.gather(*(asyncio.wait_for(session.emit(event, state), 2)
                               for session in server.registry.sessions), return_exceptions=True)

    media = MediaPlayers(lambda state: broadcast("media.changed", state))
    commands = CustomCommands(changed=lambda state: broadcast("command.changed", state))
    server.request_handlers.update(dict.fromkeys(("command.list", "command.run"), commands.request))
    calls = CallPause(media)
    server.request_handlers.update(dict.fromkeys(("call.state", "call.disable"), calls.request))
    server.on_disconnected = calls.disconnected
    server.request_handlers.update(dict.fromkeys(["media.get", *MEDIA_METHODS], media.request))
    bluetooth = None
    bluetooth_session = os.environ.get("ANDROID_LINUX_BRIDGE_BLUETOOTH_SESSION")
    if bluetooth_session != "1" and os.environ.get("ANDROID_LINUX_BRIDGE_BLUETOOTH_PROBE") == "1":
        bluetooth = BluetoothProfile(server, probe_only=True, audio=audio)
    elif bluetooth_session != "0":
        bluetooth = BluetoothProfile(server, probe_only=False, audio=audio)
    ipc_server = IpcServer(server.registry, server.pairing, audio=audio, files=server.files, commands=commands)
    notifications.active_session = lambda device_id: next(
        (session for session in server.registry.sessions if session.device_id == device_id), None
    )
    def on_event(session, event, data):
        if session not in server.registry.sessions:
            return
        if event == "bluetooth.pairing.open" and bluetooth is not None and session.transport == "wifi":
            address = data.get("address")
            if address == server.bluetooth_address and isinstance(address, str):
                bluetooth.request_pairing(session, address)
            return
        if event == "bluetooth.pairing.done" and bluetooth is not None and session.transport == "wifi":
            bluetooth.finish_pairing(session)
            return
        notifications.dispatch(session, event, data)
        clipboard.dispatch(session, event, data)
        ipc_server.battery_event(session, event, data)
        ipc_server.find_phone_event(session, event, data)

    server.on_event = on_event
    stop_event = asyncio.Event()

    loop = asyncio.get_running_loop()
    for signal_name in (signal.SIGINT, signal.SIGTERM):
        loop.add_signal_handler(signal_name, stop_event.set)

    await server.start()
    notifications.start()
    clipboard.start()
    background = [asyncio.create_task(advertisement.run()), asyncio.create_task(media.run())]
    if bluetooth is not None:
        background.append(asyncio.create_task(bluetooth.run()))
    try:
        await ipc_server.start()
        try:
            print("Daemon is running...")
            await stop_event.wait()
        finally:
            await _safe_close("IPC server", ipc_server.close())
    finally:
        for task in background:
            task.cancel()
        await asyncio.gather(*background, return_exceptions=True)
        audio.close()
        await _safe_close("server", server.close())
        await _safe_close("clipboard", clipboard.close())
        await _safe_close("notifications", notifications.close())


async def toggle_audio(address: str | None) -> None:
    ipc = IpcClient()
    try:
        await ipc.connect()
        result = await ipc.request("audio.route.toggle", {"address": address}, timeout=15)
        print("Phone audio switched to PC." if result["on_pc"] else "Phone audio returned to phone.")
    finally:
        await ipc.close()


def run() -> None:
    parser = argparse.ArgumentParser(prog="android-linux-bridge-daemon")
    parser.add_argument("--toggle-phone-audio", action="store_true")
    parser.add_argument("--phone", metavar="ADDRESS")
    parser.add_argument("--ble-rssi", metavar="CODE",
                        help="Record experimental RSSI samples for the code shown on Android")
    parser.add_argument("--duration", metavar="SECONDS", type=int,
                        help="Seconds to scan with --ble-rssi (default 300)")
    args = parser.parse_args()
    if args.ble_rssi is not None:
        duration = 300 if args.duration is None else args.duration
        if args.toggle_phone_audio or args.phone is not None or not 1 <= duration <= 300:
            parser.error("--ble-rssi runs independently for 1–300 seconds")
        try:
            code = experiment_code(args.ble_rssi)
            asyncio.run(sample_rssi(code, duration))
        except (RuntimeError, ValueError) as error:
            print(str(error), file=sys.stderr)
            raise SystemExit(1) from None
        except KeyboardInterrupt:
            pass
        return
    if args.duration is not None:
        parser.error("--duration requires --ble-rssi")
    if args.toggle_phone_audio:
        try:
            asyncio.run(toggle_audio(args.phone))
        except (OSError, RuntimeError, ProtocolError) as error:
            print(str(error) or "The daemon did not respond.", file=sys.stderr)
            raise SystemExit(1) from None
        return
    if args.phone is not None:
        parser.error("--phone requires --toggle-phone-audio")
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(name)s: %(message)s")
    try:
        asyncio.run(main())
    except IpcStartupError as exception:
        print(
            f"Cannot start daemon: {exception}",
            file=sys.stderr,
        )
        raise SystemExit(1) from None


if __name__ == "__main__":
    run()
