<a id="top"></a>

# AVToolbox icon and splash concepts

**TLDR** · Compare four icon and startup screen pairs in the [gallery](gallery.html) or [side-by-side image](comparison.png). Each concept includes individual previews and Android resources.

**Table of contents**

- [Concepts](#concepts)
- [Files](#files)
- [Android resources](#android-resources)

## Concepts

| Concept | Look | Launcher | Splash |
| --- | --- | --- | --- |
| Signal Peel | A play wedge opens into an audio signal. Plum, lilac, and lime match AVToolbox’s current palette. | [Launcher](signal_peel/launcher.png) | [Splash](signal_peel/splash.png) |
| Film Cut | A perforated frame sits above two audio strips in warm amber and terracotta. | [Launcher](film_cut/launcher.png) | [Splash](film_cut/splash.png) |
| Switchboard | A single signal branches into two outputs in cobalt and ice blue. | [Launcher](switchboard/launcher.png) | [Splash](switchboard/splash.png) |
| Mono Press | A cream, ink, and red mark draws on the shapes of a record and play button. | [Launcher](mono_press/launcher.png) | [Splash](mono_press/splash.png) |

[↑ Top](#top)

## Files

- `launcher.png` is a 512 × 512 square preview.
- `splash.png` is a 1080 × 2160 preview of the centered mark and solid startup color.
- `res/` contains the editable Android resources for each launcher and splash pair.

[↑ Top](#top)

## Android resources

The launcher comes with a legacy vector, Android 8+ foreground and background layers, and an Android 13+ monochrome layer for themed icons. All marks fit the inner 66 × 66 dp adaptive icon safe zone. [Adaptive icons](https://developer.android.com/develop/ui/compose/system/icon_design_adaptive)

The startup mark is a static 288 × 288 dp vector with a solid window background. For the standard Android splash, use it for `windowSplashScreenAnimatedIcon` and use the paired color resource for `windowSplashScreenBackground`. Mono Press uses dark system bar content against the light startup color. [Splash screens](https://developer.android.com/develop/ui/views/launch/splash-screen)

[↑ Top](#top)
