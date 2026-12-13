import io
import unittest
from datetime import datetime, timezone
from types import SimpleNamespace

from daemon.features.ble_experiment import SERVICE_UUID, experiment_code, recorder


class BleExperimentTest(unittest.TestCase):
    def test_records_only_the_selected_phone_and_does_not_log_addresses(self):
        output = io.StringIO()
        code = experiment_code("00aBcD12")
        now = datetime(2026, 1, 2, 3, 4, tzinfo=timezone.utc)
        detect = recorder(code, output, lambda: now)
        device = SimpleNamespace(address="00:01:02:03:04:05")
        detect(device, SimpleNamespace(service_data={}, rssi=-10))
        detect(device, SimpleNamespace(service_data={SERVICE_UUID: b"abcd"}, rssi=-20))
        detect(device, SimpleNamespace(service_data={SERVICE_UUID: code}, rssi=-57))
        detect(device, SimpleNamespace(service_data={SERVICE_UUID: code}, rssi=-75))
        self.assertEqual(output.getvalue().splitlines(), [
            "timestamp_utc,rssi_dbm",
            "2026-01-02T03:04:00.000+00:00,-57",
            "2026-01-02T03:04:00.000+00:00,-75",
        ])

    def test_rejects_invalid_codes(self):
        for value in ("", "ab cd 12 34", "123456789", "abcdefgh"):
            with self.assertRaises(ValueError):
                experiment_code(value)
