# Windows viewer parity
The desktop viewer initializes the same shared ViewerData as iOS before the root UI is composed, and installs the same view-only request gate. Existing Windows data directories are retained. Desktop media uses bundled FFmpeg and Skia, and the existing Rhino plugin engine; the tray toggle is the existing Windows preference rather than a separate silent-audio switch.
 
Entry points:
- Windows 2.0.6 sidebar: Home, People, Library, Tasks, Me. Files is inside Library. The grouped profile has drive and library management, playback and subtitles, privacy and app settings. Normal and dark appearance use a device-local preference.
- Library management: import, organization, duplicates, update library/scan progress, person index, background keep-alive.
- Automatic processing: recognition, covers/portraits, sync, computer task review; more tools expanded initially on supported desktop platforms: model import, lookup settings, wake-up, plugins.
- Windows uses native desktop playback, tray and file picker. iOS-only AirPlay, Picture in Picture, Face ID and VLC controls are not Windows implementations. App updates must use the fork's Windows releases; the upstream auto-updater is disabled to avoid installing a different app.
 
Run `:shots:run --args=verify-windows-viewer` with the fake drive. Run `:shots:run --args=verify-ios-profile` to capture Windows portrait fallback and the uncropped featured video in `build/ios-profile/windows-*.png`. Native mpv playback, subtitle synchronization, real cloud writes, MSI upgrades and iPhone remote operation require separate device checks. The Windows test workflow produces artifacts only.
