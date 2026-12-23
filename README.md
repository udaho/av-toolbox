<a id="top"></a>

# AVToolbox

**TLDR** · Preview, trim, and join media on Android. Export individual audio tracks and edit tags and cover artwork.

**Table of contents**

- [Build and install](#build-and-install)
- [Versioning](#versioning)
- [Preview and export](#preview-and-export)
- [Trim and join media](#trim-and-join-media)
- [Edit metadata](#edit-metadata)
- [Settings and file access](#settings-and-file-access)
- [Media libraries](#media-libraries)
- [Icon and splash concepts](#icon-and-splash-concepts)

## Build and install

Open `av-toolbox` in Android Studio with JDK 17 or newer, Android SDK 36, Build Tools 36.0.0, NDK 27.1.12297006, and CMake 3.22.1. On Windows, use the build script from the project folder.

```powershell
.\build-and-install.bat
.\build-and-install.bat --build-only
.\build-and-install.bat emulator-5554
```

With one authorized USB device, the script builds for that device's CPU and stream-installs the APK while preserving app data. It builds a universal APK when no USB device is ready. Pass `--build-only` to always build the universal APK, or pass a serial from `adb devices -l` to select a particular device or emulator. The script prints the full APK path. [Build script](build-and-install.bat)

The universal APK is under `app/build/outputs/apk/debug/`. A device build is under `app/build/device/<abi>/outputs/apk/debug/`. Run `./gradlew :app:assembleDebug` for a universal build on macOS or Linux.

The Android package is `com.humga.avtoolbox`. The app supports Android 7.0 and newer on 64-bit ARM and x86 devices.

[↑ Top](#top)

## Versioning

The app module declares `versionName` and `versionCode` in Gradle, following ReadWithMe. Keep both values unchanged for routine changes. Update them together when a release version is explicitly chosen. The current version is 0.1.8 with version code 9. Tap the app icon or open **Settings → About** to see the installed version and the build timestamp. The timestamp uses local time by default, and the **UTC** toggle applies to file dates across AVToolbox. [App build configuration](app/build.gradle.kts)

[↑ Top](#top)

## Preview and export

1. Choose a video from Android Files, use **Open with → AVToolbox** from a file manager, or reopen a file from **Recent files**. Choose **Resume editing** to restore its saved timeline, edit history, track selection, and encoding choices. Drafts also appear under **Saved drafts** when their files leave the recent list.
2. Play or scrub the video. Use **Preview audio** to switch among playable tracks.
3. Check the tracks and tap **Export** to save each as a separate file. **Match source** uses a compatible format for each track whenever possible. You can also choose a specific output format. Under **Audio encoding**, select the method or set bitrate or Vorbis quality, sample rate, and channels for re-encoding.
4. Review the proposed filenames, destination, duration, and method for each output. Start the export or choose a location for **Save As**. Long exports continue while you use other apps.
5. Open **Export history** to follow the progress of each file, retry unsaved extraction tracks, or open, share, and edit the tags of a finished output. Enable notifications in the app to see when jobs finish.

Open **Audio presets** in the editor or Settings to save format, quality, effects, filename template, and destination together. Choose **Batch extract** on the home screen, select several videos, and review the proposed files using a preset or your current defaults. Each video goes into the export queue as a separate job.

Audio output supports MP3, Ogg Vorbis, Ogg Opus, FLAC, WAV, and M4A (AAC). AVToolbox defaults to stream copy for compatible tracks and re-encodes when conversion or validation requires it. When a device lacks playback support for a source codec, tracks may still be available for export. Encoding surround audio to MP3 mixes it down to stereo.

Each export inherits the video's text tags and compatible embedded cover art. When the selected audio track has its own value for a tag, that value takes priority over the video-wide value.

Tap **MediaInfo** below the filename to inspect its modified time, container, duration, file size, streams, codecs, and tags. Size includes the exact byte count. Timestamp tags such as creation time use the selected time zone. The modified time uses the app’s time-zone preference, which starts in local time. Tap **UTC** to switch, select text to copy part of the report, or tap **Copy all** to copy the whole report. Use **Rename** below the filename to change its name when the provider grants write access. Press Back from the preview and confirm **Close this file?** to return to the file chooser.

[↑ Top](#top)

## Trim and join media

- The timeline ruler shows the visible time range. Pinch the waveform or use **Zoom in** and **Zoom out** to change the scale. Drag the highlighted window in the overview beneath the waveform, or use the arrow buttons to move through a zoomed timeline. Tap the waveform or filmstrip to seek, and use **Previous frame** or **Next frame** for precise video positioning.
- Play or pause directly below the waveform. That button controls the same preview, including **Preview edits** and **Loop cut**. Video thumbnails fit the source aspect ratio, so portrait clips show more frames across the filmstrip.
- Each audio channel has its own waveform lane with a fixed amplitude scale. Wide views show signed peaks, closer views connect individual samples, and the deepest zoom shows each sample as a separate stem and dot.
- Drag the handles to set the export start and end, or tap **Exact times** to enter timestamps. Tap **Add cut** to exclude a section at the playhead, then drag its handles or enter its timestamps. Turn on **Preview edits** to play the kept sections together or select a cut and tap **Loop cut** to check the join.
- After trimming or cutting a video, tap **Save edited video as** to save a new MP4 or Matroska file with the primary video and all audio tracks. Under **Video encoding**, choose the container, codec, bitrate, resolution, frame rate, and audio encoding. Stream copy is the default for compatible streams. Video cuts align to keyframes, and audio-only cuts align to packet boundaries. If a cut moves, AVToolbox shows total time added and removed before you choose to keep the stream copy or re-encode using the requested edit. You can still export selected audio tracks separately.
- Use **Choose audio** to make the same edits to a music file. Tap **Save As** and choose MP3, Ogg Vorbis, Ogg Opus, FLAC, WAV, or M4A (AAC). **Audio encoding** controls the conversion.
- **Undo** and **Redo** apply to timeline edits, including trim handles and removed cuts. AVToolbox saves edits as you make them. **Discard draft** clears the saved timeline and export choices for that file.
- In encoding options, **Fades at joins** soften the audio around cuts or appended sections without shortening the output. **Normalize loudness** applies the selected LUFS target. The export review shows which outputs require re-encoding for these effects.
- Use **Append files** to join two or more audio or video files in the order shown. Append copies encoded streams when their parameters match and the selected output supports them. If stream copy is incompatible or fails validation, AVToolbox re-encodes the join and shows the method used in the result.
- Audio append uses the first audio stream of each input. Video append writes MP4 or Matroska and uses each input’s primary video. It matches audio tracks by order and inserts silence for missing tracks during re-encoding.
- Open **Encoding options** to set the fallback codecs, bitrates, video resolution and frame rate, and audio sample rate and channel layout. H.264 and H.265 encoding depend on the device. Vorbis uses a quality level.

[↑ Top](#top)

## Edit metadata

1. Tap **Edit tags** on the main screen and choose an MP3, Ogg, FLAC, WAV, MP4, MOV, MKV, or WebM file.
2. Edit the title, artists, album, album artist, genre, or date. Populated tags appear above **More tags**. Open the fold to find additional empty fields and add custom tags. Clear an existing field to remove it. In a multi-track Ogg file, **Tag track** selects the stream whose tags you want to edit.
3. In **Cover artwork**, view, add, replace, or remove the cover for MP3, Ogg, FLAC, MP4, MOV, or MKV.
4. Tap **Save original** to update the file in its current location. Use **Save tagged copy** to write a separate file through Android Files. You can open or share the saved file from the editor.

MP3 saves write ID3v2.4 tags and Ogg uses Vorbis comments. AVToolbox verifies the edited tags and media streams before writing. A backup protects in-place saves. If a save is interrupted, reopen the file in the editor to recover it. Read-only files can be saved as a tagged copy.

[↑ Top](#top)

## Settings and file access

Settings remembers the default extraction and audio Save As formats, audio and video encoding options, destination folder, and filename template. Encoding changes on an open file apply to that file. The default settings apply when you open a file. The default template `{video}_track_{track}` produces a name such as `Interview_track_01.mp3`. Templates support `{video}`, `{track}`, and `{language}`. AVToolbox adds the extension automatically.

**Preserve modified date** is on by default. Edits and exports carry over the input file’s date when the Android file provider allows it. Appending uses the first file’s date.

Android Files grants read access to the selected video and lets you grant lasting read and write access to a chosen output directory. On Android 10 and newer, AVToolbox can save directly to `Music/AVToolbox` through MediaStore. On earlier versions, choose a folder before the first export. [Android file access documentation](https://developer.android.com/training/data-storage/shared/documents-files)

[↑ Top](#top)

## Media libraries

AndroidX Media3 plays previews. FFmpegKit Audio 8.1.9 runs FFmpeg and FFprobe on the device. The dependency is dynamically linked. Its publisher lists the corresponding source and build instructions in the project repository. [FFmpegKit Audio release](https://mvnrepository.com/artifact/dev.ffmpegkit-maintained/ffmpeg-kit-audio/8.1.9) · [Corresponding source and build instructions](https://github.com/ffmpegkit-maintained/ffmpeg/blob/main/docs/CORRESPONDING-SOURCE.md)

[↑ Top](#top)

## Icon and splash concepts

The launcher and dark startup screen use Channel with a hex-nut cutout and a center dot for the bolt hole. [Compare the nut and gear](design/dark-mode/comparison.png) · [Design assets](design/dark-mode/README.md)

[↑ Top](#top)
