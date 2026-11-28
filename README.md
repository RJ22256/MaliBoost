<div align="center">

# ⚡ MaliBoost

**System-wide frame generation for Android, built for Arm Mali GPUs.**

Smoother gameplay in any game: no root, no game mods. Think *Lossless Scaling*, but on your phone.

[![Build](https://github.com/RJ22256/MaliBoost/actions/workflows/build.yml/badge.svg)](https://github.com/RJ22256/MaliBoost/actions/workflows/build.yml)
[![Release](https://img.shields.io/github/v/release/RJ22256/MaliBoost?include_prereleases&label=download&color=32D4FF)](https://github.com/RJ22256/MaliBoost/releases/latest)
![Android 14+](https://img.shields.io/badge/Android-14%2B-3DDC84?logo=android&logoColor=white)
![GPU](https://img.shields.io/badge/GPU-Mali%20%7C%20Immortalis-0091BD?logo=arm&logoColor=white)
![Root](https://img.shields.io/badge/root-not%20needed-brightgreen)

**[⬇ Download the latest APK](https://github.com/RJ22256/MaliBoost/releases/latest)**

</div>

---

## Why?

Snapdragon phones get vendor frame generation. Mali phones don't: Dimensity, Exynos, Tensor and Helio devices get nothing. MaliBoost fills that gap with a frame generator written for how Mali GPUs actually work.

## Features

- 🎮 **Works with any game.** It captures the game's output, so the game needs no support.
- ⚡ **Any ratio.** 30→60, 40→120, 45→90… The timing comes from frame timestamps, so there's no fixed 2× mode.
- 🧠 **Mali-aware presets.** It detects your GPU generation (Midgard, Bifrost, Valhall or 5th Gen) and picks settings to match.
- 👆 **Touch-through overlay.** Taps go straight to the game.
- 🔋 **Idle-aware.** Nothing is redrawn when nothing has changed.
- 📊 **FPS counter.** Shows game fps next to output fps.

## How it works

```
game ──► single-app capture ──► luma pyramid (½ → 1/16)
                                     │
               previous frame ───────┴─► coarse→fine block matching ─► median filter
                                                                          │
     every vsync: warp both real frames to the target time and blend ◄────┘
                                │
                     touch-through overlay
```

1. Android 14's **single-app capture** records only the game, never MaliBoost's overlay.
2. **Symmetric block matching** works out motion at the midpoint between two frames. It goes coarse to fine, so every generated pixel gets a vector and there are no holes.
3. A **3×3 vector median** removes bad vectors without blurring edges.
4. Both real frames are **warped and blended**. Where the two warps disagree (occlusion), the nearer frame is used instead, which avoids ghosting.

### Tuned for Mali

| Optimisation | Why it matters on Mali |
|---|---|
| Fragment shaders only (GLES 3.0) | Mali's strongest path, and it also runs on Bifrost and Midgard |
| `mediump` / fp16 maths | fp16 runs at double rate on Mali |
| `glInvalidateFramebuffer` every pass | The tile-based GPU never reloads old framebuffers, the biggest bandwidth saving |
| Immutable textures (`glTexStorage2D`) | Lets the driver use AFBC compression |
| No depth/stencil, no CPU readbacks | Zero wasted bandwidth and no pipeline stalls |

### Presets

| Preset | Capture res | Motion field | Typical GPUs |
|---|---|---|---|
| Performance | 50% | 1/8 | G52, G51, G31, T-series |
| Balanced | 67% | 1/8 | G57, G68, G310, G72/76 |
| Quality | 75% | 1/4 | G77, G78, G610, G710 |
| Ultra | 100% | 1/4 | G715, G720, G925 (Immortalis) |

## Install & use

1. Download `MaliBoost-x.y.z.apk` from [Releases](https://github.com/RJ22256/MaliBoost/releases/latest) and install it. You'll need to allow installing from unknown sources.
2. Open MaliBoost and tap **Turn on overlay**. Enable **MaliBoost overlay** in Accessibility.
   > If Android says the setting is restricted, open *App info → ⋮ → Allow restricted settings* first.
3. Tap **Start**. In the prompt, choose **"A single app"** and pick your game.
4. **Cap the game itself at 30, 40 or 60 fps.** Generating frames needs GPU headroom.
5. To stop, tap **Stop** in the notification.

## Limitations

- **Android 14 or newer only.** Single-app capture is what keeps the overlay out of the captured image.
- **About one game frame of extra input lag.** Every interpolation-based frame generator has this, DLSS-FG and LSFG included.
- **Warping artifacts** can appear in very fast motion and around HUD edges.
- **Some games show black.** Games that block screen recording (FLAG_SECURE, some anti-cheat) can't be captured.
- **Sideload only.** Google Play doesn't allow accessibility overlays for this use.

## Build from source

You need JDK 17, the Android SDK and Gradle 8.9 (or open the project in Android Studio).

```bash
gradle assembleRelease
# → app/build/outputs/apk/release/app-release.apk
```

Every push is built by GitHub Actions. Pushing a `v*` tag publishes a release.

### Release signing

Without the secrets below, CI signs builds with a throwaway debug key, and updates may then need an uninstall first. To sign every release with your own key, run:

```bash
keytool -genkeypair -v -keystore release.jks -alias maliboost -keyalg RSA -keysize 2048 -validity 10000
base64 -w0 release.jks   # copy the output
```

Then add these under **Settings → Secrets and variables → Actions**:
`KEYSTORE_BASE64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS` (`maliboost`), `SIGNING_KEY_PASSWORD`.

## Project layout

```
app/src/main/java/com/maliboost/app/
├── FrameGenEngine.kt   GL thread, frame ring, pacing, passes
├── Shaders.kt          copy · luma pyramid · motion search · median · interpolation
├── GpuInfo.kt          Mali detection & presets
├── CaptureService.kt   MediaProjection foreground service
├── OverlayService.kt   touch-through output overlay
└── MainActivity.kt     settings UI
```

## Contributing

Bug reports with your **phone model, GPU (shown in the app), game and Android version** help the most. PRs are welcome, especially tuning for specific Mali GPUs.
