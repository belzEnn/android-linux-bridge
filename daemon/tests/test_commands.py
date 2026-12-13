import os
import sys
import tempfile
import unittest
from pathlib import Path

from daemon.features.commands import CustomCommands


class CustomCommandsTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name)
        self.commands = CustomCommands(self.path / "commands.json")

    async def configure(self, *argv):
        await self.commands.save_configuration({"commands": [
            {"id": "test", "label": "Test command", "argv": list(argv)},
        ]})

    async def test_only_ids_are_accepted_and_no_shell_is_used(self):
        target = self.path / "args"
        await self.configure(
            sys.executable, "-c", "import pathlib, sys; pathlib.Path(sys.argv[1]).write_text(sys.argv[2])",
            str(target), "$(echo expanded); *",
        )
        self.assertEqual(await self.commands.request(None, "command.list", {}),
                         {"commands": [{"id": "test", "label": "Test command"}]})
        for params in ({"id": "unknown"}, {"id": "test", "argv": ["other"]}):
            with self.assertRaisesRegex(RuntimeError, "Unknown command ID"):
                await self.commands.request(None, "command.run", params)
        await self.commands.request(None, "command.run", {"id": "test"})
        self.assertEqual(target.read_text(), "$(echo expanded); *")

    async def test_hanging_process_is_killed_and_reaped(self):
        pidfile = self.path / "pid"
        await self.configure(sys.executable, "-c",
                             "import os, pathlib, sys, time; pathlib.Path(sys.argv[1]).write_text(str(os.getpid())); time.sleep(60)",
                             str(pidfile))
        self.commands.timeout = 0.5
        with self.assertRaisesRegex(RuntimeError, "timed out"):
            await self.commands.request(None, "command.run", {"id": "test"})
        with self.assertRaises(ProcessLookupError):
            os.kill(int(pidfile.read_text()), 0)

    async def test_invalid_save_preserves_existing_config(self):
        await self.configure("true")
        with self.assertRaises(RuntimeError):
            await self.commands.save_configuration({"commands": [{"id": "bad"}]})
        self.assertEqual((await self.commands.read_configuration({}))["commands"][0]["argv"], ["true"])
