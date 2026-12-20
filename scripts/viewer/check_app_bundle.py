"""Validate the Piko app bundle, URL handlers and playback capabilities."""
import plistlib
import sys
import zipfile

APP = "Payload/Piko.app/"


def require(ok, message):
    if not ok:
        raise ValueError(message)


def check(archive, *, resigned=False):
    def read_info(path):
        info = plistlib.loads(archive.read(path + "Info.plist"))
        binary = info["CFBundleExecutable"]
        require(binary and "/" not in binary and archive.getinfo(path + binary).file_size > 0,
                f"Missing executable in {path}")
        return info

    app = read_info(APP)
    modes = app.get("UIBackgroundModes", [])
    require("audio" in modes, "Background audio disabled")
    require("location" not in modes and not any(key.startswith("NSLocation") for key in app),
            "Unexpected location capability")
    require(not app.get("NSSupportsLiveActivities"), "Test activities enabled")
    schemes = {s for entry in app["CFBundleURLTypes"] for s in entry.get("CFBundleURLSchemes", [])}
    require({"magnet", "ed2k"} <= schemes and "piko-live" not in schemes, "Unexpected URL schemes")
    require(not any(n.startswith(APP + "PlugIns/PikoLive.appex/") for n in archive.namelist()), "Unexpected test extension")
    require(app["MinimumOSVersion"] == "15.0" and app["CFBundleIdentifier"], "Invalid host metadata")
    if resigned:
        for path in (APP,):
            for item in ("embedded.mobileprovision", "_CodeSignature/CodeResources"):
                require(archive.getinfo(path + item).file_size > 0, f"Missing {path}{item}")


if __name__ == "__main__":
    import argparse
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("ipa")
    parser.add_argument("--resigned", action="store_true", help="Also check sideload profile and signature files")
    args = parser.parse_args()
    try:
        with zipfile.ZipFile(args.ipa) as archive:
            check(archive, resigned=args.resigned)
    except (KeyError, ValueError, OSError, plistlib.InvalidFileException, zipfile.BadZipFile) as exc:
        sys.exit(f"Invalid Piko IPA: {exc}")
    print("Piko package structure OK")
