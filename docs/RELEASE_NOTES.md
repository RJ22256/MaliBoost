## ⚡ MaliBoost 0.2.0

### Fixed
- **Game fps no longer halves.** Capture, motion estimation and display now run on separate GPU threads, so the capture never waits. In 0.1 a blocked display swap stalled the system compositor and cut the game's own frame rate in half.
- **Output no longer stuck at the game's fps.** The overlay now asks Android for the screen's top refresh rate, so the display can't drop to 30 Hz with the game. The FPS chip shows the screen's current Hz.
- Lower GPU cost overall: the overlay draws at capture resolution and the display hardware scales it up for free.

### New
- **In-game menu.** Tap the floating ⚡ bubble while playing to change the multiplier, quality, latency, engine and FPS counter live.
- **Multiplier:** 2×, 3×, 4×, or Max (fill the display refresh rate).
- **Latency modes:** Smooth, Balanced and Low latency.
- **Lossless Scaling engine (optional):** go to Engine → Import Lossless.dll and pick your own copy from Lossless Scaling on Steam. LSFG then runs via lsfg-vk-android (Vulkan).
- **Root boosts (optional):** lock the screen at its max refresh rate and pin the Mali GPU at full clock while frame gen runs. Both are restored on stop.
- **Redesigned app** and a new icon.

### Install
Download `MaliBoost-0.2.0.apk` below and install it. If you sideloaded an earlier test build, uninstall that first. Enable **MaliBoost overlay** in Accessibility, tap **Start**, then choose **A single app** and pick your game.
