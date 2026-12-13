import asyncio
import logging
from dataclasses import dataclass

from dbus_fast import AuthError, BusType, InvalidAddressError, Message, MessageType
from dbus_fast.aio import MessageBus

PREFIX = "org.mpris.MediaPlayer2."
ROOT = "org.mpris.MediaPlayer2"
PLAYER = f"{ROOT}.Player"
PATH = "/org/mpris/MediaPlayer2"
DBUS = "org.freedesktop.DBus"
PROPERTIES = "org.freedesktop.DBus.Properties"
METHODS = {"media.play_pause": "PlayPause", "media.next": "Next", "media.previous": "Previous"}


@dataclass(frozen=True)
class Player:
    name: str
    owner: str
    label: str
    title: str
    artist: str
    status: str

    def state(self):
        return dict(player=self.label, title=self.title, artist=self.artist, status=self.status)


class MediaPlayers:
    def __init__(self, changed):
        self.players: dict[str, Player] = {}
        self.changed = changed
        self._bus = None
        self._dirty = asyncio.Event()
        self._last_state = self.state()

    def selected(self):
        return min(self.players.values(), key=lambda p: (p.status != "Playing", p.name), default=None)

    def state(self):
        player = self.selected()
        return player.state() if player else dict(player=None, title="", artist="", status="Stopped")

    async def request(self, session, method, params):
        if method == "media.get":
            return self.state()
        player = self.selected()
        if player is None:
            raise RuntimeError("No media player is available")
        await self.control(player, METHODS[method])
        return {"ok": True}

    async def control(self, player, method):
        await self._check_owner(player)
        await self._call(Message(destination=player.owner, path=PATH, interface=PLAYER, member=method))

    async def playback_status(self, player):
        await self._check_owner(player)
        return (await self._properties(player.owner, PLAYER)).get("PlaybackStatus")

    async def _check_owner(self, player):
        current = self.players.get(player.name)
        if current is not None and current.owner == player.owner:
            owner, = await self._dbus("GetNameOwner", "s", player.name)
            if owner == player.owner:
                return
        raise RuntimeError("Media player has quit")

    async def _call(self, message):
        if self._bus is None:
            raise RuntimeError("Desktop D-Bus is unavailable")
        reply = await asyncio.wait_for(self._bus.call(message), 2)
        if reply is None or reply.message_type != MessageType.METHOD_RETURN:
            raise RuntimeError("MPRIS call failed")
        return reply.body

    async def _dbus(self, method, signature="", *args):
        return await self._call(Message(destination=DBUS, path="/org/freedesktop/DBus",
                                        interface=DBUS, member=method, signature=signature, body=list(args)))

    async def _properties(self, owner, interface):
        body = await self._call(Message(destination=owner, path=PATH, interface=PROPERTIES,
                                        member="GetAll", signature="s", body=[interface]))
        return {key: variant.value for key, variant in body[0].items()}

    async def _advance(self, players):
        self.players = players
        state = self.state()
        if state != self._last_state:
            self._last_state = state
            await self.changed(state)

    async def _read_player(self, name):
        try:
            owner, = await self._dbus("GetNameOwner", "s", name)
            properties = await self._properties(owner, PLAYER)
            root = await self._properties(owner, ROOT)
            metadata = properties.get("Metadata", {})
            title = metadata["xesam:title"].value if "xesam:title" in metadata else ""
            artists = metadata["xesam:artist"].value if "xesam:artist" in metadata else []
            status = properties.get("PlaybackStatus", "Stopped")
            return Player(name, owner, str(root.get("Identity") or name.removeprefix(PREFIX))[:512],
                          str(title)[:4096], ", ".join(map(str, artists))[:4096], str(status)[:32])
        except (RuntimeError, TimeoutError, TypeError, AttributeError):
            # A player can disappear between ListNames and GetAll.
            return None

    async def _refresh(self):
        names, = await self._dbus("ListNames")
        players = await asyncio.gather(*(self._read_player(name) for name in names if name.startswith(PREFIX)))
        await self._advance({player.name: player for player in players if player is not None})

    def _signal(self, message):
        if message.message_type == MessageType.SIGNAL:
            if (message.sender == DBUS and message.member == "NameOwnerChanged"
                    and message.body and message.body[0].startswith(PREFIX)):
                self._dirty.set()
            elif (message.interface == PROPERTIES and message.member == "PropertiesChanged"
                  and message.path == PATH and message.body and message.body[0] in {PLAYER, ROOT}):
                self._dirty.set()
        return False

    async def run(self):
        while True:
            tasks = []
            try:
                self._bus = await asyncio.wait_for(MessageBus(bus_type=BusType.SESSION).connect(), 3)
                self._bus.add_message_handler(self._signal)
                for rule in (
                    "type='signal',sender='org.freedesktop.DBus',member='NameOwnerChanged',arg0namespace='org.mpris.MediaPlayer2'",
                    "type='signal',interface='org.freedesktop.DBus.Properties',member='PropertiesChanged',path='/org/mpris/MediaPlayer2'",
                ):
                    await self._dbus("AddMatch", "s", rule)
                disconnected = asyncio.create_task(self._bus.wait_for_disconnect())
                tasks.append(disconnected)
                self._dirty.set()
                while not disconnected.done():
                    update = asyncio.create_task(self._dirty.wait())
                    tasks.append(update)
                    await asyncio.wait({update, disconnected}, return_when=asyncio.FIRST_COMPLETED)
                    if disconnected.done():
                        disconnected.result()
                        break
                    tasks.pop()
                    self._dirty.clear()
                    await self._refresh()
            except (AuthError, InvalidAddressError, OSError, EOFError, RuntimeError) as error:
                logging.getLogger(__name__).debug("MPRIS disconnected: %s", error)
            finally:
                for task in tasks:
                    task.cancel()
                await asyncio.gather(*tasks, return_exceptions=True)
                if self._bus is not None and self._bus.connected:
                    self._bus.disconnect()
                self._bus = None
            await self._advance({})
            await asyncio.sleep(3)
