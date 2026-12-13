import asyncio
import contextlib


class CallPause:
    def __init__(self, media):
        self.media = media
        self.active = set()
        self.paused = []
        self._lock = asyncio.Lock()

    async def request(self, session, method, params):
        if method == "call.disable":
            self.disconnected(session)
            return {"ok": True}
        active = params.get("active")
        if type(active) is not bool:
            raise RuntimeError("Expected a boolean call state")
        async with self._lock:
            if not session.connected:
                return {"ok": True}
            if active and session not in self.active:
                first = not self.active
                self.active.add(session)
                if first:
                    await self._pause(session)
            elif not active and session in self.active:
                self.active.remove(session)
                if not self.active:
                    await self._resume(session)
        return {"ok": True}

    async def _pause(self, session):
        for player in tuple(self.media.players.values()):
            if not session.connected or session not in self.active:
                return
            if player.status == "Playing":
                with contextlib.suppress(RuntimeError, OSError):
                    if await self.media.playback_status(player) == "Playing" and session in self.active:
                        await self.media.control(player, "Pause")
                        if session in self.active and session.connected:
                            self.paused.append(player)

    async def _resume(self, session):
        paused, self.paused = self.paused, []
        for player in paused:
            with contextlib.suppress(RuntimeError, OSError):
                if (session.connected and await self.media.playback_status(player) == "Paused"
                        and session.connected):
                    await self.media.control(player, "Play")

    def disconnected(self, session):
        if session in self.active:
            self.active.remove(session)
            self.paused.clear()
