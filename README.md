# NexView

Drive a TV/monitor from a Xiaomi Pad 6 over HDMI: the tablet is the remote, the
external screen is the media surface.

**Version 0.4.7** · Kotlin · ExoPlayer (Media3) · `Presentation` · secondary-display app launcher · Shizuku remote

## Build status

`./gradlew assembleDebug` completes successfully.

| Item | Value |
| --- | --- |
| Debug APK | `app/build/outputs/apk/debug/app-debug.apk` (~10 MB) |
| Application ID | `dev.azeez.nexview` |
| Gradle / AGP / Kotlin | 8.11.1 / 8.7.3 / 2.0.21 |
| compileSdk / targetSdk / minSdk | 35 / 35 / 26 |
| Java toolchain | JDK 17 or 21 |

## Verified on hardware

Tested on a Xiaomi Pad 6 (`23043RP34I`, `pipa`), HyperOS
`OS2.0.14.0.UMZINXM`, Android 14, with a Samsung S34C65xU ultrawide monitor
(3440×1440, 21:9) over USB-C → HDMI.

- **Case A confirmed**: `HDMI Screen` is exposed as display `id=2`,
  `3440×1440 @ 60 Hz`, with `FLAG_PRESENTATION | FLAG_SECURE |
  FLAG_SUPPORTS_PROTECTED_BUFFERS | FLAG_TRUSTED`.
- Our `Presentation` window is created with `mDisplayId=2`,
  `ty=PRESENTATION`, fill×fill, and a visible surface while the tablet keeps
  the remote UI.
- 1080p AVC playback decodes on the TV at ~30 fps with no drops.
- Audio follows the display route: HDMI while the TV is the playback target,
  tablet speakers when the user forces the tablet route. `dumpsys audio` reports
  the selected device while media renders on the external display.
- **Existing apps can run on the TV.** VLC
  (`org.videolan.vlc/.gui.MainActivity`) and system Settings were both
  verified resumed on `Display #2` via `ActivityOptions.setLaunchDisplayId(2)`.

### Screenshots of the TV are blocked

The HDMI display has `FLAG_SECURE` (HDCP), so `screencap -d 2` returns a 0-byte
file. Verification uses `dumpsys window`, `dumpsys activity`, `dumpsys
SurfaceFlinger` and `dumpsys audio` instead. Do not treat an empty screenshot as
a rendering failure.

## Build and install

HyperOS cancels the streaming installer with
`INSTALL_FAILED_USER_RESTRICTED`. Push install works:

```bash
# from the project root
./gradlew assembleDebug
adb install --no-streaming -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n dev.azeez.nexview/.MainActivity
```

The tablet has a single USB-C port. To keep adb while HDMI is connected, enable
**Wireless debugging** and connect over Wi-Fi:

```bash
adb tcpip 5555
adb connect <tablet-ip>:5555
```

Then unplug USB, plug in HDMI, and keep using adb over Wi-Fi.

> `local.properties` contains the build machine's SDK path. Android Studio
> regenerates it; for CLI builds set `ANDROID_HOME` or edit `sdk.dir`.

## What works in 0.4.7

- A visible **Open media** button for local video, audio and photo selection
  through the system file picker (SAF, no storage permissions); network URLs are
  available from the same picker.
- Direct `http://` / `https://` media URLs, including HLS playlists.
- Independent rendering on a secondary display via `Presentation`.
- `Fit`, `Fill` and `Crop` aspect modes for video and photos.
- Tablet-side play/pause, seek bar, stop, aspect controls and current title.
- Live display detection with automatic presentation creation/dismissal.
- **Open app on TV**: pick an installed audio or video app and start it on the
  external display with its own UI and player. The picker is backed by a
  `<queries>` manifest entry so Android 11+ package visibility does not hide
  apps such as VLC. It filters by Android's audio/video app categories; apps
  without either category are intentionally not listed.
- **Take back TV**: dismisses the handed-off app's display usage from our side
  and restores the built-in presentation player.
- **Display diagnostics** dialog with every display, flags, resolution, refresh
  rate and HDR types.
- `ACTION_VIEW` support, so media can be opened from other apps or adb.

### Remote control for the TV app (Shizuku)

When a third-party app runs on the TV, the tablet acts as keyboard/mouse/touchpad
and media-key remote.

- Controls: D-pad (up/down/left/right/center/back/menu), back and menu keys.
- **Enter** key button sends `KEYCODE_ENTER` to the focused TV app.
- **Send** button sends typed text to the focused TV app via
  `input -d <displayId> text <string>`.
- **Keyboard / mouse**: a touchpad card on the tablet where tap = click, drag =
  move and two-finger scroll = scroll, with coordinates mapped to the TV
  display. Touchpad and captured physical-mouse clicks are injected as mouse
  input at the displayed cursor position. In mirror mode, the tablet screen
  itself is the touch surface; press Back to exit mirror mode.
- Media keys: play/pause, ±10 s, stop, prev, next and volume — routed through
  `AudioManager.dispatchMediaKeyEvent`.
- Implementation: Shizuku binds a shell-uid `ShellUserService` that runs the
  Android `input` command (`moe.shizuku.privileged.api`, API 13). The starter
  command is resolved from the installed Shizuku APK's `nativeLibraryDir`, since
  Shizuku 13 no longer ships `start.sh`.

### Audio routing and multichannel downmix

- NexView’s built-in player can route audio to the TV / HDMI or tablet speakers
  from the audio-output card; **Auto** follows Android’s routing. This setting
  does not control audio from third-party apps handed off to the TV.
- When the route is the TV / HDMI, the 6.1 (5.1) track is sent to the TV as-is.
- When the route is the tablet speakers, the same 6.1 track is folded down to
  stereo before the `AudioTrack` is created (explicit 5.1→stereo mixing
  matrix), because Media3 has no default coefficients for 6→2 and the first
  attempt threw `UnsupportedOperationException`.
- Route changes rebuild the audio output instead of mutating a live track, to
  avoid platform-level teardown races.

### Tablet is a controller while the TV plays

When content is playing on the external display, the tablet shows the title and
controls only — no duplicate video surface. The TV remains the media display.

## Using existing players on the TV

1. Connect HDMI and confirm the status card reports the external display.
2. Tap **Open app on TV** and choose a supported audio/video app (e.g. VLC).
3. The app starts on the TV; the tablet stays usable as the remote.
4. Tap **Take back TV** to return to this app's own presentation player.

Implementation detail: the launched activity uses
`ActivityOptions.makeBasic().setLaunchDisplayId(displayId)` plus
`FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_MULTIPLE_TASK`. `MULTIPLE_TASK` is what
keeps the launch on display 2 when the app already has a task on the tablet
display. While an app is handed off, our own `Presentation` is dismissed so it
cannot draw over the other app.

The launched app handles its own fullscreen and aspect behaviour. On a 21:9 TV,
16:9 content normally pillarboxes; VLC's own aspect/zoom controls can crop or
stretch it if desired.

## The Case A vs Case B checkpoint

Tap **Inspect displays** (or use the overflow menu) and read the report:

- **Case A** — a display with `id != 0` and `PRESENTATION` is listed. Android
  exposes an independent display and `Presentation` rendering works.
- **Case B** — only the built-in display is listed, or the only secondary
  display is an OS mirror surface. HyperOS is mirroring, and a non-root app
  cannot render independent content on the TV.

## Architecture

```
MainActivity (tablet UI)
 ├─ SAF pickers / URL dialog
 ├─ ExoPlayer (single instance)
 ├─ DisplayManager listener ──► ExternalPresentation (TV window)
 │                               ├─ PlayerView (video)
 │                               ├─ ImageView  (photo)
 │                               └─ now-playing text (audio)
 ├─ App picker ──────────────► startActivity(..., setLaunchDisplayId(2))
 └─ Fit / Fill / Crop applied to both surfaces
```

ExoPlayer drives one `PlayerView` surface at a time: the TV while our own content
is playing on the external display, otherwise the tablet. Launching another app on
the TV pauses our player and dismisses our presentation first.

While the TV owns playback, the tablet is a pure controller: it shows the media
title and controls, and no duplicate video surface is rendered.

Audio can be set to the TV / HDMI or to the tablet speakers, or Auto. When Auto or
the TV / HDMI route is active, the track is played as-is; when the tablet-speaker
route is forced, a stereo fold-down of the 5.1 track is applied before the audio
track is created.

## Known limitations

- Screenshots of the external display are blocked by HDCP (`FLAG_SECURE`).
- Some third-party apps ignore secondary displays, force themselves back to the
  tablet display, or refuse to play DRM content off the primary display. VLC and
  Settings are verified; not every app will behave.
- An app that is already running on the tablet may reuse its existing task
  instead of moving to the TV despite `MULTIPLE_TASK` (app-dependent).
- Playlists, a media library browser and streaming-service integrations are not
  implemented.
- HTTP is allowed (`usesCleartextTraffic="true"`) for direct network URLs;
  tighten this with a network security config before shipping.
- Photos use `ImageView.setImageURI`; very large images may be memory-heavy and
  need downsampling later.
- Our own playback pauses when the app leaves the foreground (no media
  session/service). A handed-off app on the TV is unaffected.
- No automated tests yet; verification is manual on the tablet.

## Project layout

```
app/src/main/java/dev/azeez/nexview/
  MainActivity.kt           tablet UI, playback, display management, app hand-off
  ExternalPresentation.kt   TV window (video / photo / now-playing)
  AspectMode.kt             Fit / Fill / Crop mapping
  MediaItemInfo.kt          media model
app/src/main/res/
  layout/activity_main.xml
  layout/presentation_media.xml
  menu/menu_main.xml
```
