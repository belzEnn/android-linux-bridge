import unittest
from unittest.mock import AsyncMock, Mock, call

from daemon.features.calls import CallPause
from daemon.features.media import Player


class CallPauseTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.playing = Player("browser", ":1.1", "Browser", "", "", "Playing")
        self.paused = Player("native", ":1.2", "Native", "", "", "Paused")
        self.media = Mock(
            players={"browser": self.playing, "native": self.paused},
            playback_status=AsyncMock(side_effect=["Playing", "Paused"]),
            control=AsyncMock(),
        )
        self.calls = CallPause(self.media)
        self.phone = Mock(connected=True)

    async def state(self, active, phone=None):
        return await self.calls.request(phone or self.phone, "call.state", {"active": active})

    async def test_resume_only_players_paused_by_the_daemon(self):
        await self.state(True)
        await self.state(True)
        await self.state(False)
        await self.state(False)
        self.assertEqual(self.media.control.await_args_list, [call(self.playing, "Pause"), call(self.playing, "Play")])

    async def test_disconnect_forgets_paused_players_even_if_another_phone_is_on_a_call(self):
        await self.state(True)
        other = Mock(connected=True)
        await self.state(True, other)
        self.calls.disconnected(self.phone)
        await self.state(False, other)
        await self.state(False)
        self.media.control.assert_awaited_once_with(self.playing, "Pause")

    async def test_opting_out_mid_call_does_not_resume(self):
        await self.state(True)
        await self.calls.request(self.phone, "call.disable", {})
        await self.state(False)
        self.media.control.assert_awaited_once_with(self.playing, "Pause")

    async def test_rejects_invalid_call_state(self):
        with self.assertRaisesRegex(RuntimeError, "boolean"):
            await self.state(1)
