import io
import plistlib
import unittest
import zipfile
from pathlib import Path

from check_live_ipa import APP, EXT, check


class LivePackageTests(unittest.TestCase):
    def setUp(self):
        self.files = {}
        self.info = {}
        for path, name, minimum, bundle in [(APP, "Piko", "15.0", "dev.test"),
                                             (EXT, "PikoLive", "16.1", "dev.test.PikoLive")]:
            source = Path(__file__).resolve().parents[2] / "iosApp" / name / "Info.plist"
            info = plistlib.loads(source.read_bytes())
            info.update(CFBundleIdentifier=bundle, MinimumOSVersion=minimum, CFBundleExecutable=name,
                        CFBundleShortVersionString="2.0.2", CFBundleVersion="2000002")
            self.info[path] = info
            self.files[path + name] = b"binary"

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

    def test_stripped_extension(self):
        self.info.pop(EXT)
        with self.assertRaises(KeyError):
            self.verify()

    def test_missing_binary(self):
        self.files.pop(EXT + "PikoLive")
        with self.assertRaises(KeyError):
            self.verify()

    def test_bad_metadata(self):
        for path, field, value in [(EXT, "CFBundleIdentifier", "other.live"), (EXT, "CFBundleVersion", "1"),
                                   (APP, "NSSupportsLiveActivities", False), (APP, "CFBundleURLTypes", []),
                                   (EXT, "MinimumOSVersion", "17.0"), (APP, "MinimumOSVersion", "16.1")]:
            with self.subTest(field=field):
                old = self.info[path][field]
                self.info[path][field] = value
                with self.assertRaises(ValueError):
                    self.verify()
                self.info[path][field] = old

    def test_resigned_requires_both_profiles(self):
        self.info[EXT]["CFBundleIdentifier"] = "dev.test.renamed"
        for path in (APP, EXT):
            self.files[path + "_CodeSignature/CodeResources"] = b"signature"
        self.files[APP + "embedded.mobileprovision"] = b"app"
        with self.assertRaises(KeyError):
            self.verify(True)
        self.files[EXT + "embedded.mobileprovision"] = b"widget"
        self.verify(True)


if __name__ == "__main__":
    unittest.main()
