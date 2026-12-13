# Windows viewer parity
The desktop viewer initializes the same shared ViewerData as iOS before the root UI is composed, and installs the same view-only request gate. Existing Windows data directories are retained. Desktop media uses bundled FFmpeg and Skia, and the existing Rhino plugin engine; the tray toggle is the existing Windows preference rather than a separate silent-audio switch.
 
Entry points:
- Sidebar: People, Recent, Files, Transfers, Me. The Me page contains library management, automatic processing, computer tasks, playback, permissions and diagnostics.
- Library management: import, organization, duplicates, update library/scan progress, person index, background keep-alive.
- Automatic processing: recognition, covers/portraits, sync, computer task review; more tools expanded initially on supported desktop platforms: model import, lookup settings, wake-up, plugins.
- Windows uses native desktop playback, tray and file picker. iOS-only AirPlay, Picture in Picture, Face ID and VLC controls are not Windows implementations. App updates must use the fork's Windows releases; the upstream auto-updater is disabled to avoid installing a different app.
 
No claim of full parity or runtime validation is made until desktop CI and Windows UI testing pass.
