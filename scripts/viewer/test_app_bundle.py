import io
import plistlib
import unittest
import zipfile
from pathlib import Path

from check_app_bundle import APP, check


class PackageTests(unittest.TestCase):
    def setUp(self):
        self.files = {}
        self.info = {}
        info = plistlib.loads((Path(__file__).resolve().parents[2] / "iosApp/Piko/Info.plist").read_bytes())
        info.update(CFBundleIdentifier="dev.test", MinimumOSVersion="15.0", CFBundleExecutable="Piko")
        self.info[APP] = info
        self.files[APP + "Piko"] = b"binary"

    def verify(self, resigned=False):
        data = io.BytesIO()
        with zipfile.ZipFile(data, "w") as out:
            for path, info in self.info.items():
                out.writestr(path + "Info.plist", plistlib.dumps(info, fmt=plistlib.FMT_BINARY))
            for path, content in self.files.items():
                out.writestr(path, content)
        with zipfile.ZipFile(data) as archive:
            check(archive, resigned=resigned)

    def test_background_audio_required(self):
        self.info[APP]["UIBackgroundModes"].remove("audio")
        with self.assertRaisesRegex(ValueError, "Background audio disabled"):
            self.verify()

    def test_no_location_capability(self):
        for change in ({"UIBackgroundModes": ["audio", "location"]},
                       {"NSLocationWhenInUseUsageDescription": "test"}):
            with self.subTest(change=change):
                previous = self.info[APP]
                self.info[APP] = {**previous, **change}
                with self.assertRaisesRegex(ValueError, "Unexpected location capability"):
                    self.verify()
                self.info[APP] = previous

    def test_original(self):
        self.verify()

    def test_probe_rejected(self):
        self.files[APP + "PlugIns/PikoLive.appex/PikoLive"] = b"test"
        with self.assertRaises(ValueError):
            self.verify()

    def test_missing_binary(self):
        self.files.pop(APP + "Piko")
        with self.assertRaises(KeyError):
            self.verify()

    def test_bad_metadata(self):
        for path, field, value in [(APP, "CFBundleURLTypes", []), (APP, "MinimumOSVersion", "16.1")]:
            with self.subTest(field=field):
                old = self.info[path][field]
                self.info[path][field] = value
                with self.assertRaises(ValueError):
                    self.verify()
                self.info[path][field] = old

    def test_resigned_requires_profile(self):
        self.files[APP + "_CodeSignature/CodeResources"] = b"signature"
        with self.assertRaises(KeyError):
            self.verify(True)
        self.files[APP + "embedded.mobileprovision"] = b"app"
        self.verify(True)


if __name__ == "__main__":
    unittest.main()
