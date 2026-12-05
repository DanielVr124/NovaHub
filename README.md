# NovaHub Android prototype

NovaHub is a responsive Android app shell designed for Android phones and Meta Quest 3 (as a 2D Android app).

## Included in this prototype
- Home, Tools, Connect, Discover, and global Settings
- NovaLink device list, connection preview, and app settings
- NovaDrop, NovaClipboard, and NovaNotes mock workspaces
- Responsive phone and wide-screen layouts
- Locally bundled interface; no network required to open the app

## Current limitations
This is the first installable interface prototype. Device discovery, Sunshine streaming, phone streaming, clipboard sync, and file transfer are not implemented yet. NovaLink's Windowed and Immersed choices are currently UI previews.

## Build
GitHub Actions builds a debug APK on pushes to `main` and on manual workflow runs. Download the `NovaHub-debug-apk` artifact from the Actions run.

Build requirements: JDK 17, Android SDK Platform 35, and Gradle 8.9.
