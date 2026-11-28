<p align="center">
  <img src="docs/banner.png" alt="MaliBoost — system-wide frame generation for Arm Mali GPUs" width="100%">
</p>

<p align="center">
  <a href="https://github.com/RJ22256/MaliBoost/releases/latest"><img src="https://img.shields.io/github/v/release/RJ22256/MaliBoost?include_prereleases&style=for-the-badge&label=Download&color=7C5CFF" alt="Download"></a>
  <a href="https://github.com/RJ22256/MaliBoost/actions/workflows/build.yml"><img src="https://img.shields.io/github/actions/workflow/status/RJ22256/MaliBoost/build.yml?branch=main&style=for-the-badge&label=Build" alt="Build"></a>
  <img src="https://img.shields.io/badge/Android-14%2B-32D4FF?style=for-the-badge&logo=android&logoColor=white" alt="Android 14+">
  <img src="https://img.shields.io/badge/Root-not%20required-3DDC97?style=for-the-badge" alt="No root">
</p>

<p align="center">
  Smoother gameplay in any Android game on Dimensity, Exynos, Tensor and Helio phones.<br>
  MaliBoost generates in-between frames on the GPU and shows them over the game, much like Lossless Scaling does on PC.
</p>

---

## Highlights

| | |
|---|---|
| **Works with any game** | Captures the game's output, so the game doesn't need to support anything. No root, no mods. |
| **2× · 3× · 4× · Max** | Choose a multiplier or fill your display's refresh rate. Pacing comes from real frame timestamps. |
| **Built for Mali** | Fragment-only GLES 3.0 pipeline, fp16 maths, tile-friendly passes. Presets cover Midgard through Immortalis. |
| **Root boosts** *(optional)* | Lock the screen at its max refresh rate and pin the GPU clock while you play. |
| **In-game menu** | A floating ⚡ button opens live settings while you play: multiplier, quality, latency, engine and FPS counter. |
| **Lossless Scaling engine** *(optional)* | Import your own `Lossless.dll` to use LSFG instead of the built-in engine. |
| **Touch-through overlay** | Your taps go straight to the game. |

## Getting started

1. **Download** the latest `MaliBoost-x.y.z.apk` from [Releases](https://github.com/RJ22256/MaliBoost/releases/latest) and install it.
2. **Enable the overlay.** Open MaliBoost and tap *Enable* next to *Game overlay*. Then turn on **MaliBoost overlay** in Accessibility.
   <sub>If the switch is greyed out: *Settings → Apps → MaliBoost → ⋮ → Allow restricted settings*.</sub>
3. **Start.** Tap **Start**, choose **"A single app"** and pick your game.
4. **Tweak in-game.** Tap the ⚡ bubble to change settings live. Stop from the bubble menu or the notification.

> [!TIP]
> Cap the game at a steady **30–60 fps** so the GPU has headroom to generate frames. If the game's own fps drops, pick a lower **Quality** preset.

## Settings

| Setting | What it does |
|---|---|
| **Multiplier** | Output frames per game frame. *Max* fills the display refresh rate. |
| **Quality** | Capture resolution and motion detail. *Auto* picks a preset from your GPU. |
| **Latency** | *Smooth* buffers a full game frame. *Low latency* waits less, at the cost of an occasional repeated frame. |
| **Engine** | *MaliBoost* (built in) or *Lossless Scaling* (needs your `Lossless.dll`). |
| **Flow scale / Performance** | LSFG only. Lower values are faster. |

### Quality presets

| Preset | Capture | Motion field | Typical GPUs |
|---|---|---|---|
| Performance | 50% | 1/8 | G52, G51, G31, Mali-T |
| Balanced | 67% | 1/8 | G57, G68, G310, G72, G76 |
| Quality | 75% | 1/4 | G77, G78, G610, G710 |
| Ultra | 100% | 1/4 | G715, G720, G925 (Immortalis) |

## Lossless Scaling engine (optional)

MaliBoost can run **LSFG**, the frame generation from [Lossless Scaling](https://store.steampowered.com/app/993090/Lossless_Scaling/), through [lsfg-vk-android](https://github.com/GameNative/lsfg-vk-android).

- You need your own copy of Lossless Scaling. Copy `Lossless.dll` from its Steam folder to your phone, then use **Engine → Import Lossless.dll**.
- MaliBoost converts the shaders on your phone, keeps only the converted shaders and deletes its copy of the DLL. Nothing is bundled or uploaded.
- It needs Vulkan with AHardwareBuffer support. If LSFG can't start on your GPU, MaliBoost switches back to its own engine automatically.

> [!NOTE]
> LSFG needs Vulkan with AHardwareBuffer support and is experimental on Mali. Please report how it runs on your GPU.

## How it works

```
game ─► single-app capture ─► [capture thread] copy into frame ring
                                     │
                       [worker thread] luma pyramid → coarse-to-fine block matching → median
                                     │            (or LSFG via Vulkan)
                                     ▼
              [presenter, every vsync] warp both real frames to the target time and blend
                                     │
                          touch-through overlay (hardware-scaled)
```

<details>
<summary><b>Technical details</b></summary>

- **Three threads, one EGL share group.** The capture thread only latches and copies, so it never blocks SurfaceFlinger. The worker builds motion data. The presenter runs on Choreographer vsync. GPU ordering uses GL fence syncs, with no CPU stalls.
- **Symmetric block matching** solves for motion at the midpoint between two frames, so every generated pixel has a vector and there are no holes. A 3×3 vector median removes outliers. Where the two warped frames disagree (occlusion), the nearer real frame is used instead of a blend, which avoids ghosting.
- **Mali-friendly.** `glInvalidateFramebuffer` before every pass stops the tiler reloading old contents. Textures use immutable storage so the driver can apply AFBC. Maths is `mediump`. There are no depth buffers and no CPU readbacks. The overlay buffer is capture-sized and scaled up by the display hardware for free.
- **Single-app capture** (Android 14+) keeps the overlay out of the captured image.

</details>

## Limitations

- Android **14 or newer** only.
- Adds about **one game frame of input lag**, like every interpolation-based frame generator.
- Fast motion and HUD edges can show warping.
- Games that block screen recording show up black.
- Sideload only. Google Play doesn't allow accessibility overlays for this use.

## Troubleshooting

<details>
<summary><b>The game runs slower with MaliBoost on</b></summary>

Pick a lower **Quality** preset in the ⚡ menu, and cap the game at 30 fps. Both the game and the frame generator share the GPU.
</details>

<details>
<summary><b>Black screen</b></summary>

The game blocks screen capture, or you chose "Entire screen". Restart and choose **A single app**.
</details>

<details>
<summary><b>Accessibility switch is greyed out</b></summary>

Android restricts sideloaded apps. Open *App info → ⋮ → Allow restricted settings*, then enable the overlay again.
</details>

## Building

You need JDK 17, the Android SDK and Gradle 8.9 (or Android Studio).

```bash
gradle assembleRelease
```

Clone with `--recursive` to include the optional LSFG engine ([lsfg-vk-android](https://github.com/GameNative/lsfg-vk-android), a submodule). It needs NDK `27.3.13750724` and CMake `3.22.1`. Without the submodule, the app builds without LSFG.

<details>
<summary><b>Release signing</b></summary>

CI signs with a debug key unless these Actions secrets are set: `KEYSTORE_BASE64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`.

```bash
keytool -genkeypair -v -keystore release.jks -alias maliboost -keyalg RSA -keysize 2048 -validity 10000
base64 -w0 release.jks
```
</details>

## Credits

- [lsfg-vk](https://github.com/PancakeTAS/lsfg-vk) by PancakeTAS and [lsfg-vk-android](https://github.com/GameNative/lsfg-vk-android) by GameNative (MIT): the LSFG Vulkan backend.
- [Lossless Scaling](https://store.steampowered.com/app/993090/Lossless_Scaling/) by THS: the LSFG algorithm and shaders. MaliBoost isn't affiliated with Lossless Scaling.

<p align="center"><sub>Made for the Mali crowd ⚡</sub></p>
