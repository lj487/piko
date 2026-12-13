#!/usr/bin/env bash
# Build/cache a device framework, then assemble a sideloadable unsigned IPA.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"
: "${CONFIGURATION:?}"
: "${VERSION:?}"
: "${VERSION_CODE:?}"
: "${RUNNER_TEMP:?}"
case "$CONFIGURATION" in Release|Debug) ;; *) exit 2;; esac
[[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
[[ "$VERSION_CODE" =~ ^[0-9]+$ ]]
BUNDLE="$RUNNER_TEMP/piko-prelinked"
case "$1" in
  link)
    if [ ! -f "$BUNDLE/PikoKit.framework/PikoKit" ] || [ ! -d "$BUNDLE/compose-resources" ]; then
      rm -rf "$BUNDLE"
      mkdir -p "$BUNDLE/resources/app"
      RAM_MB=$(( $(sysctl -n hw.memsize) / 1024 / 1024 ))
      HEAP=$(( RAM_MB - 3072 ))
      if [ "$HEAP" -lt 8192 ]; then echo "Insufficient linker RAM: $RAM_MB MiB"; exit 1; fi
      if [ "$HEAP" -gt 11264 ]; then HEAP=11264; fi
      chmod +x gradlew
      export PLATFORM_NAME=iphoneos ARCHS=arm64 BUILT_PRODUCTS_DIR="$BUNDLE/resources" UNLOCALIZED_RESOURCES_FOLDER_PATH=app
      ./gradlew ":ui:link${CONFIGURATION}FrameworkIosArm64" :ui:syncComposeResourcesForIos \
        -Ppiko.enableAndroid=false -Ppiko.enableIos=true \
        "-Dorg.gradle.jvmargs=-Xmx${HEAP}m -XX:MaxMetaspaceSize=1024m -XX:+UseG1GC -Dfile.encoding=UTF-8" \
        '-Dkotlin.daemon.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=512m -XX:+UseG1GC' \
        --no-daemon --max-workers=1 --no-configuration-cache --build-cache --console=plain --stacktrace \
        2>&1 | tee "$RUNNER_TEMP/piko-link.log"
      LOWER="$(printf '%s' "$CONFIGURATION" | tr '[:upper:]' '[:lower:]')"
      cp -R "ui/build/bin/iosArm64/${LOWER}Framework/PikoKit.framework" "$BUNDLE/"
      mv "$BUNDLE/resources/app/compose-resources" "$BUNDLE/compose-resources"
      rm -rf "$BUNDLE/resources"
    fi
    lipo -verify_arch arm64 "$BUNDLE/PikoKit.framework/PikoKit"
    test -n "$(find "$BUNDLE/compose-resources" -type f -print -quit)"
    tar -C "$BUNDLE" -cf "$RUNNER_TEMP/piko-prelinked.tar" PikoKit.framework compose-resources
    ;;
  package)
    mkdir -p "$BUNDLE" dist
    tar -C "$BUNDLE" -xf "$RUNNER_TEMP/piko-prelinked.tar"
    lipo -verify_arch arm64 "$BUNDLE/PikoKit.framework/PikoKit"
    SDK="$(xcrun --sdk iphoneos --show-sdk-version)"
    case "$SDK" in 27*) ;; *) echo "Expected iOS 27 SDK, got $SDK"; exit 1;; esac
    command -v xcodegen >/dev/null || brew install xcodegen
    (cd iosApp && xcodegen generate)
    FW="ui/build/xcode-frameworks/$CONFIGURATION/iphoneos$SDK"
    mkdir -p "$FW" ui/build/prelinked-compose-resources
    cp -R "$BUNDLE/PikoKit.framework" "$FW/"
    cp -R "$BUNDLE/compose-resources" ui/build/prelinked-compose-resources/
    # Sideloading requires a device .app, not an xcarchive. Compile once
    # with the prelinked framework; do not invoke Gradle from Xcode.
    xcodebuild -project iosApp/Piko.xcodeproj -scheme Piko \
      -configuration "$CONFIGURATION" -sdk iphoneos -destination 'generic/platform=iOS' \
      -derivedDataPath "$RUNNER_TEMP/piko-build" \
      ARCHS=arm64 ONLY_ACTIVE_ARCH=YES CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO \
      CODE_SIGN_IDENTITY= PIKO_SKIP_KOTLIN_BUILD=YES \
      "MARKETING_VERSION=$VERSION" "CURRENT_PROJECT_VERSION=$VERSION_CODE" \
      build 2>&1 | tee "$RUNNER_TEMP/piko-xcode.log"
    APP="$RUNNER_TEMP/piko-build/Build/Products/$CONFIGURATION-iphoneos/Piko.app"
    test -f "$APP/Piko"
    lipo -verify_arch arm64 "$APP/Piko"
    lipo -verify_arch arm64 "$APP/Frameworks/MobileVLCKit.framework/MobileVLCKit"
    mkdir -p "$RUNNER_TEMP/piko-payload/Payload"
    cp -R "$APP" "$RUNNER_TEMP/piko-payload/Payload/"
    OUT="$ROOT/dist/piko-ios-arm64-$VERSION-$CONFIGURATION.ipa"
    (cd "$RUNNER_TEMP/piko-payload" && zip -qry "$OUT" Payload)
    python3 - "$OUT" "$VERSION" "$VERSION_CODE" <<'PY'
import plistlib, sys, zipfile
path, version, build = sys.argv[1:]
with zipfile.ZipFile(path) as z:
    prefix = "Payload/Piko.app/"
    names = z.namelist()
    assert z.testzip() is None, "IPA CRC failure"
    assert prefix + "Piko" in names
    assert any(n.startswith(prefix + "compose-resources/") and not n.endswith("/") for n in names)
    assert prefix + "Frameworks/MobileVLCKit.framework/MobileVLCKit" in names
    assert prefix + "COPYING.txt" in names
    info = plistlib.loads(z.read(prefix + "Info.plist"))
    assert info["MinimumOSVersion"] == "15.0", info
    assert info["CFBundleShortVersionString"] == version, info
    assert str(info["CFBundleVersion"]) == build, info
    assert info["DTSDKName"].startswith("iphoneos27"), info
PY
    (cd dist && shasum -a 256 *.ipa > SHA256SUMS.txt)
    ;;
  *) echo "Usage: $0 link|package"; exit 2 ;;
esac
