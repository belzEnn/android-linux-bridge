import asyncio
import contextlib
import json
import os
import re
import signal
import tempfile
from dataclasses import dataclass
from pathlib import Path

MAX_CONFIG_BYTES = 48 * 1024


@dataclass(frozen=True)
class Command:
    id: str
    label: str
    argv: tuple[str, ...]

    def description(self):
        return {"id": self.id, "label": self.label}


def parse_commands(data):
    if not isinstance(data, list) or len(data) > 64:
        raise RuntimeError("Expected a list of up to 64 commands")
    commands = {}
    for row in data:
        if not isinstance(row, dict) or set(row) != {"id", "label", "argv"}:
            raise RuntimeError("Each command needs id, label and argv")
        command_id, label, argv = row["id"], row["label"], row["argv"]
        if not isinstance(command_id, str) or not re.fullmatch(r"[a-zA-Z0-9_-]{1,64}", command_id):
            raise RuntimeError("Command IDs must contain 1–64 letters, digits, underscores or hyphens")
        if command_id in commands:
            raise RuntimeError(f"Duplicate command ID: {command_id}")
        if not isinstance(label, str) or not label.strip() or len(label) > 128:
            raise RuntimeError("A command needs a label of up to 128 characters")
        if (not isinstance(argv, list) or not 1 <= len(argv) <= 64
                or not all(isinstance(arg, str) and "\0" not in arg and len(arg) <= 4096 for arg in argv)
                or not argv[0].strip()):
            raise RuntimeError("argv must list a program followed by its arguments")
        commands[command_id] = Command(command_id, label, tuple(argv))
    return commands


class CustomCommands:
    def __init__(self, path=None, *, timeout=10, changed=None):
        config_home = Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config"))
        self.path = path or config_home / "android-linux-bridge" / "commands.json"
        self.timeout = timeout
        self.changed = changed
        self._running = 0

    def _load(self):
        try:
            with self.path.open("rb") as file:
                raw = file.read(MAX_CONFIG_BYTES + 1)
        except FileNotFoundError:
            return {}
        if len(raw) > MAX_CONFIG_BYTES:
            raise RuntimeError("Commands configuration exceeds 48 KiB")
        try:
            return parse_commands(json.loads(raw))
        except (json.JSONDecodeError, UnicodeError, RecursionError) as error:
            raise RuntimeError("Commands configuration is not valid JSON") from error

    async def read_configuration(self, params):
        return {"commands": [
            {**command.description(), "argv": list(command.argv)} for command in self._load().values()
        ]}

    async def save_configuration(self, params):
        rows = params.get("commands")
        commands = parse_commands(rows)
        raw = (json.dumps(rows, ensure_ascii=True, indent=2) + "\n").encode()
        if len(raw) > MAX_CONFIG_BYTES:
            raise RuntimeError("Commands configuration exceeds 48 KiB")
        self.path.parent.mkdir(parents=True, mode=0o700, exist_ok=True)
        with tempfile.NamedTemporaryFile(dir=self.path.parent, prefix=".commands-", delete=False) as file:
            temporary_path = Path(file.name)
            try:
                file.write(raw)
                file.flush()
                os.fsync(file.fileno())
                temporary_path.replace(self.path)
            finally:
                temporary_path.unlink(missing_ok=True)
        if self.changed:
            await self.changed(self._catalog(commands))
        return {"ok": True}

    @staticmethod
    def _catalog(commands):
        return {"commands": [command.description() for command in commands.values()]}

    async def request(self, session, method, params):
        commands = self._load()
        if method == "command.list":
            return self._catalog(commands)
        command_id = params.get("id")
        if set(params) != {"id"} or not isinstance(command_id, str) or command_id not in commands:
            raise RuntimeError("Unknown command ID")
        if self._running >= 4:
            raise RuntimeError("Too many commands are already running")
        self._running += 1
        try:
            return await self._run(commands[command_id])
        finally:
            self._running -= 1

    async def _run(self, command):
        starting = asyncio.create_task(asyncio.create_subprocess_exec(
            *command.argv, start_new_session=True, stdin=asyncio.subprocess.DEVNULL,
            stdout=asyncio.subprocess.DEVNULL, stderr=asyncio.subprocess.DEVNULL,
        ))
        try:
            process = await asyncio.shield(starting)
        except asyncio.CancelledError:
            process = await starting
            await self._kill(process)
            raise
        except OSError as error:
            raise RuntimeError(f"Could not start {command.label}") from error
        try:
            return_code = await asyncio.wait_for(process.wait(), self.timeout)
        except TimeoutError:
            await self._kill(process)
            raise RuntimeError("Command timed out") from None
        except asyncio.CancelledError:
            await self._kill(process)
            raise
        if return_code != 0:
            raise RuntimeError(f"Command exited with status {return_code}")
        return {"ok": True}

    @staticmethod
    async def _kill(process):
        with contextlib.suppress(ProcessLookupError):
            os.killpg(process.pid, signal.SIGKILL)
        await process.wait()
