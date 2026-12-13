import unittest
from unittest.mock import AsyncMock

from dbus_fast import Variant

from daemon.features.media import PLAYER, PREFIX, ROOT, MediaPlayers


class MediaTest(unittest.IsolatedAsyncioTestCase):
    async def test_running_players_change_and_control_uses_unique_owner(self):
        changed = AsyncMock()
        media = MediaPlayers(changed)
        names = [PREFIX + "browser"]
        statuses = {":1.1": "Paused", ":1.2": "Playing"}
        owners = dict(zip([PREFIX + "browser", PREFIX + "native"], statuses))

        async def dbus(method, *args):
            return [names.copy()] if method == "ListNames" else [owners[args[1]]]

        async def properties(owner, interface):
            if interface == PLAYER:
                return {"PlaybackStatus": statuses[owner], "Metadata": {"xesam:title": Variant("s", "Track")}}
            self.assertEqual(interface, ROOT)
            return {"Identity": owner}

        media._dbus = dbus
        media._properties = properties
        media._call = AsyncMock()
        await media._refresh()
        self.assertEqual(media.state()["status"], "Paused")
        names.append(PREFIX + "native")
        await media._refresh()
        changed.assert_awaited_with(dict(player=":1.2", title="Track", artist="", status="Playing"))
        for method, member in (("media.play_pause", "PlayPause"), ("media.next", "Next"), ("media.previous", "Previous")):
            await media.request(None, method, {})
            message = media._call.await_args.args[0]
            self.assertEqual((message.destination, message.member), (":1.2", member))
        names.pop()
        await media._refresh()
        self.assertEqual(media.state()["player"], ":1.1")
        names.clear()
        await media._refresh()
        self.assertIsNone(media.state()["player"])
        with self.assertRaisesRegex(RuntimeError, "No media player"):
            await media.request(None, "media.next", {})
