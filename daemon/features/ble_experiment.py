import asyncio
import csv
import re
import sys
from datetime import datetime, timezone

SERVICE_UUID = "bccd30dd-0d2a-4066-81c0-8c516de63077"


def experiment_code(text):
    if not re.fullmatch(r"[a-fA-F0-9]{8}", text):
        raise ValueError("Expected the eight-character code shown on the phone")
    return bytes.fromhex(text)


def recorder(code, output, clock=lambda: datetime.now(timezone.utc)):
    writer = csv.writer(output, lineterminator="\n")
    writer.writerow(("timestamp_utc", "rssi_dbm"))
    output.flush()

    def detected(device, advertisement):
        if advertisement.service_data.get(SERVICE_UUID) == code:
            writer.writerow((clock().isoformat(timespec="milliseconds"), advertisement.rssi))
            output.flush()

    return detected


async def sample_rssi(code, seconds, output=sys.stdout):
    try:
        from bleak import BleakScanner
        from bleak.exc import BleakError
    except ImportError as error:
        raise RuntimeError("Install the daemon requirements to use the BLE experiment") from error
    try:
        async with BleakScanner(
            detection_callback=recorder(code, output),
            bluez={"filters": {"DuplicateData": True}},
        ):
            await asyncio.sleep(seconds)
    except (BleakError, OSError) as error:
        raise RuntimeError(f"Cannot scan with the Linux BLE adapter: {error}") from error
