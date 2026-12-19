"""Validate the archived and optionally re-signed Piko Live Activity bundles."""
import plistlib
import sys
import zipfile

APP = "Payload/Piko.app/"
EXT = APP + "PlugIns/PikoLive.appex/"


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

    app, widget = read_info(APP), read_info(EXT)
    modes = app.get("UIBackgroundModes", [])
    require("audio" in modes, "Background audio disabled")
    require("location" not in modes and not any(key.startswith("NSLocation") for key in app),
            "Unexpected location capability")
    require(app.get("NSSupportsLiveActivities") is True, "Live Activities disabled in app")
    schemes = {s for entry in app["CFBundleURLTypes"] for s in entry.get("CFBundleURLSchemes", [])}
    require({"magnet", "ed2k", "piko-live"} <= schemes, "Missing URL scheme")
    require(widget["NSExtension"]["NSExtensionPointIdentifier"] == "com.apple.widgetkit-extension",
            "Wrong extension point")
    host = app["CFBundleIdentifier"]
    child = widget["CFBundleIdentifier"]
    require(host and child.startswith(host + ".") and child != host + ".", "Extension ID does not match app")
    if not resigned:
        require(child == host + ".PikoLive", "Wrong extension bundle ID")
    require(widget["CFBundleExecutable"] == "PikoLive", "Wrong extension executable")
    require(app["MinimumOSVersion"] == "15.0" and widget["MinimumOSVersion"] == "16.1", "Wrong deployment target")
    for field in ("CFBundleVersion", "CFBundleShortVersionString"):
        require(widget[field] == app[field], f"Extension {field} must match app")
    if resigned:
        for path in (APP, EXT):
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
    print("Piko Live Activity package structure OK")
