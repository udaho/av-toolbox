<a id="top"></a>

# AVToolbox launcher and splash

**TLDR** · AVToolbox 0.1.2 uses Channel with a hex-nut cutout and a center dot for the bolt hole. The gear variant uses the same dark splash background.

**Table of contents**

- [Concepts](#concepts)
- [Android resources](#android-resources)

## Concepts

Compare the nut and gear in the [comparison image](comparison.png) or the [responsive gallery](gallery.html).

| Mark | Design | Previews |
| --- | --- | --- |
| Channel · Nut | A lavender dot reads as the hole within the negative-space nut. | [Launcher](alternatives/channel/launcher.png) · [Splash](alternatives/channel/splash.png) |
| Channel · Gear | Gear teeth shape the gap between the same two lavender contours. | [Launcher](gear/launcher.png) · [Splash](gear/splash.png) |
| Facet | A shared diagonal joins A and V. A lime crossbar picks up the app's accent. | [Launcher](alternatives/facet/launcher.png) · [Splash](alternatives/facet/splash.png) |
| Frame | Opposing corners surround a single lime track marker. | [Launcher](frame/launcher.png) · [Splash](frame/splash.png) |

[↑ Top](#top)

## Android resources

Each concept includes a 512 px launcher preview, a 1080 × 2160 splash preview, and editable resources for legacy, adaptive, and themed launchers. The splash backgrounds use `#14121D`, matching the app. Channel uses Android's system splash on Android 12 and newer and a centered drawable on earlier versions. [Adaptive icons](https://developer.android.com/develop/ui/compose/system/icon_design_adaptive) · [Splash screens](https://developer.android.com/develop/ui/views/launch/splash-screen)

[↑ Top](#top)
