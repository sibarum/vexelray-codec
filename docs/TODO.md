# TODO

Things noticed and not done, each with what was seen and where.

## Video frames: what is left for the GPU (device feed)

Since 2026-11-13 the decoder converts only the frames it shows. Every frame is decoded (`Video.decode`), and only the
ones the window wants are scaled to RGBA, in one threaded swscale pass straight into a chain's first level
(`Video.convert`). Their mips are made by `OpaqueMips`, and chains are reused. A shown frame costs the decoder thread
about 2 ms at 1080p and 4 ms from a 2160p source, and both 60 fps test clips play at 60. What is still on the CPU,
and belongs to vexelray-gui's device feed (`vexelray-gui/docs/plans/device-feed.md`, steps 2 and 3, open question 7):

- ~~**Conversion to RGBA.**~~ **Done 2026-11-14** for a video at its own size shown in a window: `Footage` keeps the decoder's planes packed (`Playable.planes`, from the first decoded frame) and the device feed converts them on the GPU (`yuv420p`, `nv12`, `yuv420p10le`, `p010le`). A scaled source (a 2160p clip opened at a side of 1920) still goes through `convert`, since its planes are not the feed's size: making the feed at the coded size would move that to the GPU too. *What it was:* The decoded planes are ready for it: `Video.planes()` gives the held frame as the decoder
  made it, as `Planes`. That is the pixel format by FFmpeg's name (`yuv420p`, `nv12`, `yuv420p10le`), the coded size,
  each plane's native memory, stride and rows, the matrix (601, 709 or 2020) and whether the range is full. Step 3
  uploads those planes and converts in the shader. The planes are valid only until the next `decode`, `seek` or
  `close`, so Footage would have to upload them, or copy them out, before it decodes on. Today it converts at that
  same point.
- ~~**Mips.**~~ **Done 2026-11-14** for a video shown in a window: its feed is on the device and the GPU makes the
  mips (`Playable.mips(false)`; `OpaqueMips` runs only for a device-free feed, a tree no window has shown).
- ~~**The copy into the feed's slot.**~~ **Done 2026-11-14**: `Player.once` copies level 0 alone into the slot's
  staging (8 MB at 1080p RGBA, a quarter less than the chain), and the frame that shows it lands it. The planes would
  make it 3 MB.
  **Then no copy at all, 2026-11-15**: a device feed lends the decoder its staging (`Playable.decodeInto`, a
  `Lender`), ffmpeg-wrapper's shim decodes each frame straight into a block of it, `Footage` keeps frames as references
  to their blocks (`Kept`), and the `Player` hands a slot over by a reference (`Playable.lent`) with nothing copied on
  the CPU; the GPU copies the planes from where the decoder put them. dav1d's AV1 did not (its wrapper has a picture
  pool of its own), so its kept frames were copied once in the shim; on Windows, FFmpeg is now built from source with
  ffmpeg-wrapper's `native/patches/libdav1d-get-buffer.patch`, and AV1 decodes in place too (0 copies seen in
  Rasterware). Linux's build does the same from source on
  AlmaLinux 8 (`build-in-container.sh`, glibc 2.28), written and not yet run; until it runs, the Linux natives in
  ffmpeg-wrapper predate the staging functions, and its `CApi` fails to load there. A source the GPU cannot convert, or a device-free feed, still takes
  the chains above.
- **`Videos.open` calls a 1080p AVI "a folder".** Seen 2026-11-14 with `big_buck_bunny_1080p_stereo.avi` in the
  GitHub folder, a regular file with two hard links, through the video-player demo launched with `java` directly as
  well as through Maven: the readout said `a folder`, which only `Files.isDirectory(path)` answers. An mp4 and an mkv
  in other folders opened. Not looked into.
- **Formats beyond 8-bit 4:2:0.** *The four above are done.* `convert` handles any format swscale knows. A shader path needs a converter per
  layout: at least `yuv420p`, `nv12` and the 10-bit `p010`/`yuv420p10le`. Anything else can fall back to `convert`.

## A Rasterware video profile

Rasterware converts media into formats chosen for size and cheap decoding. For video played through this library, the
profile should specify:

- **A keyframe interval of about 1 s.** A seek is exact: it decodes from the keyframe before the target and drops what
  it passes. With the SVT-AV1 default of about 5.3 s at 60 fps, a seek costs up to roughly 320 decoded frames; at 1 s
  it's at most 60. Footage measures what seeks cost and seeks ahead when that's cheaper than decoding on, so shorter
  GOPs make it seek more readily and recover from a stall sooner.
- **Storage at the size it will be shown.** The demo plays at a long side of 1920 (`Player.SIDE`). A 2160p source is
  decoded at 4K and scaled on every shown frame: twice what a 1080p source costs per shown frame (4 ms against 2 ms),
  and three times the decoding of every frame, shown or not (3.1 ms against 1.1 ms). Storing at the shown size removes
  both.
- **8-bit 4:2:0 (`yuv420p`)** unless the content needs more, so the GPU path's first converter covers it.

## `Footage.RUN_SECONDS` and the seek cost overlap

A target more than `RUN_SECONDS` ahead is always sought, and `Footage.skips` also seeks when that's cheaper by its own
measured costs. The fixed 2 s rule may no longer be needed. Left as it was, since it bounds the worst case before any
seek has been measured.

## Unevenly spaced frames that stand for later numbers

Footage converts a frame only if it's wanted when it is decoded. A frame of a variable-rate stream that turns out to
stand for later numbers too (the next frame comes more than one number on) has no chain for them, so they stay
missing and the decoder seeks back for them. That's correct, but slow for such streams. If it matters, ffwrap could
keep the previous decoded frame referenced, so it can still be converted once its span is known.

## A track's length on Linux

`Track.duration()` reads ffmpeg-wrapper's `ffw_audio_duration_us` (2026-11-15), rebuilt into Windows' shim only. The
Linux natives predate it, so there a track's length is -1 and a player shows no seek track for a sound file; the
lookup is optional, so nothing else changes. It comes with the next Linux decoding build
(`ffmpeg-wrapper-linux/native/build-in-container.sh`, not yet run).

## A still's feed keeps its staging for life

Since 2026-11-16 `Textures` makes each picture a one-slot device feed (`Feeds.of(w, h, 1, picture)`), written once. vexelray's
`FeedSlots` maps one staging buffer for every slot of a ring for as long as the ring lives, which is right for a feed written
again and again, and for a still is level 0 kept a second time, in host-visible memory, after the frame that showed it has
landed it. A 1024 px still costs about 9.3 MB as a feed where `GuiApp.picture` cost 5.3, so `Textures.BUDGET` (192 MB, now
counted with the staging, `Textures.cost`) holds a little over half the pictures it did. Wants, in vexelray and gui-core's
`Feed`: a feed written once (`Feeds.still(w, h, picture, level0)`, say) whose staging is freed once its slot has landed on
every device that draws it, or staging that is a transient upload buffer rather than the ring's. Then the budget's doc and
`Textures.cost` drop the staging again.
