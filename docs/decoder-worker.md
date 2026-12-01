# The decoder worker: native decoding in a process of its own

Status: **built 2026-11-21, steps 1 to 4** (shared memory for feeds; the worker and every one-off decode; playback in
a worker per video; the worker as a native executable, packaged). Windows; Linux and macOS as "Not yet" says. The design is Rasterware's FN-47 (`Pix/docs/framework-notes.md`,
"Where the boundary sits"); this says what was built, the decisions taken in the building, and what is not yet seen.
**Decoding on the GPU, built 2026-11-23** ([below](#decoding-on-the-gpu)): H.264, HEVC, AV1 and VP9 decoded by the
GPU's own decoder in the worker, shown with no copy, the CPU taking over whenever it fails; Windows run, Linux written.

## Why

A native decoder that corrupts its heap takes the whole process with it, and no `catch` can stop that. Rasterware's
FN-46 is the case that made it real: an AV1 `.webm`'s poster read again and again (`Videos.poster`) died with
`0xc0000374` in `ntdll.dll`, after about 55 rounds, from inside FFmpeg's AV1 path, so stepping through a folder of
videos was enough to lose the application. Now every native decode runs in a worker process, and a crash costs the
file it was decoding.

## What runs where

| In the worker (native code) | In the application |
| --- | --- |
| `Videos.poster`, `probe`, `slides`, `decoder` (FFmpeg) | `Videos.named`, `extensions`, `clock` |
| `Sounds.probe`, `decoder` (FFmpeg) | `Sounds.named`, `extensions` |
| `Pictures.of`, `decode`, `resource` past an SDG check (imagelib) | SDG drawings (`Sdgs`): Java, read here |
| every `Player`'s playback: the decoder, pacing, sound and its clock (`Playing`) | the feed, its slots, every transform; `Player` (`Playback`) |
| `VideoView.play(Clip)`: the clip's file, played again there (`Footage.SILENT`) | the clip itself, closed at once |

A decoder written in Java stays in the application: it cannot corrupt the native heap, and moving it would only add a
copy.

## How it is built (vexelray-codec-process)

- **`Worker`**: a process started by `WorkerCommand`, talked to over its standard input and output by a `Channel`.
  Started, it is shaken hands with: the same protocol version, its process id, and its `System.nanoTime` seven times
  over, keeping the quickest round trip, so the offset between the two clocks is known to within half of it
  (`toApp`, `toWorker`; FN-47, 6). A worker that will not start or does not answer is `WorkerUnavailable`, naming what
  is missing; there is no in-process fallback (FN-47, 4).
- **`Channel`**: symmetric calls (`Op`: arguments, answer, and optionally progress said along the way) and one-way
  `Note`s, framed on the pipe, numbered, answered out of order. One reader thread per side; a handler runs on it
  (`Handlers.on`, for what must stay in order) or on a thread of its own (`Handlers.pooled`, for decodes). A pipe that
  ends ends every call waiting with `WorkerGone`, and `onGone` hears how, exit code and all (`0xC0000374`).
- **Values cross field by field** (`Codec`, `Out`, `In`), written beside each type by the module that owns it
  (`PictureWire`, `VideoOps`, `SoundOps`): no reflection, since both ends may be native images. Lengths read are checked
  against what is left. Bytes of 256 KiB or more (a picture's sheet) go through a `Section` (vexelray-os-api, shared
  memory) handed to the reader by `DuplicateHandle`, so tens of megabytes are not pushed through the pipe a few
  kilobytes at a time. On Linux the descriptor goes over a Unix socket instead (`SCM_RIGHTS`; vexelray-os-linux's
  `LinuxSharedMemory`), which each side readies (`Section.ready`) before the handshake.
- **What a worker does** is whatever the codec modules on its class path register (`WorkerOps`, by `ServiceLoader`):
  `PictureOps`, `VideoOps`, `SoundOps`. The worker's main (`WorkerMain`) names none of them.
- **`OneOffs`**: one worker shared by every one-off decode, started at the first and again after each death. FN-47, 8:
  when it dies, every request that was in flight is asked again of a fresh worker, alone (a read-write lock: requests
  share it, a retried one holds it alone); one that kills that worker too, alone, is the one, and is answered as
  `the decoder crashed on it`; the rest are answered as usual. No worker at all: each request is answered
  `the decoder is unavailable`, the full reason logged once.
- **A motion crosses by its source's name**: `Motion.ANIMATION` is `animation`, `Footage.SOURCE` is `footage`
  (`PictureWire.name`), the same on both sides, so `motion.source() == Motion.ANIMATION` holds in the application as
  before.

## Playback (step 3): a worker per video

`Player`'s public surface is as it was (FN-47, 3). What changed is where it runs:

- **The engine is `Playing`**: what `Player`'s thread did, word for word, against a `Producer`, the feed's producer
  half (every call that thread makes on its feed). In the application a test's player (`Player.forTest`) runs it
  in-process against the feed itself (`Producer.of`), so the pacing is still tested by hand. Every other player
  (`Player.play`) is a `Playback`, and the engine runs in a worker started for that video, against a `RemoteProducer`.
- **The feed's producer half crosses as messages** (`PlayerWire`; FN-47, 5). `take`, `reclaim`, `letGo`, `stage`,
  `stageLent` and `lend` are calls with replies; hand-overs, drops, the feed's time and the stale floor are notes, in
  order with them. In the application they arrive on the channel's one reader thread, which makes them on the feed, so
  the feed still has one producer thread and its contract is unchanged. `lend` answers with a new chunk's section,
  duplicated into the worker. The feed's time, stale floor and the stamps handed over are mirrored in the worker, so
  the engine reads them without asking. Times the worker says are on the application's clock, by the measured offset.
- **The memory is the feed's, shared** (step 1). Lent: the worker's decoder writes into the feed's chunks, which it
  maps. Staged on a sharing device: into the staging's section. Otherwise (a feed in the heap, a tree no window has
  shown; a device that imports no host memory) the frame crosses with its hand-over (`HAND_OVER_COPY`): the one case a
  frame is copied, and never a feed in a window on a device that imports host memory. A feed lends memory to a worker
  only where it will be shared (`Feed.shareable`).
- **Nothing the worker says is trusted** (7): a slot it did not take, planes outside their chunk (`Feed.checkPlanes`), a
  copy of the wrong size, a restaging that differs, and it is ended as a dead one is, never a copy recorded.
- **Readouts without asking** (3): the worker says what a transport bar shows (`Playing.Readout`) after every change and
  after every command, numbered by the last command it followed, and again whenever it differs from what it last said
  (a decoder that failed on its own thread). The application takes a readout for the transport only once it follows
  the last command sent, so a play just asked for reads as asked. The position is read from the feed's own time, so it
  moves between messages; the frames' starts come once, so `frame` and `startOf` are exact; what the sound was heard
  as is a ring of shared memory the worker fills every 20 ms, read under a sequence number.
- **Commands run off the reader**: in the worker, opening and the transport's commands run in order on a thread of
  their own, since a command takes the engine's lock and the engine, holding it, waits on the application for a slot,
  whose answer the reader must be free to read.
- **A worker's death** (8): the slots it took are dropped, its tokens let go, and another worker plays on from
  `position()`, told the last stamp handed over (`Playing.resumeAfter`), so its stamps come after the old one's and the
  frame on screen stays until a newer one is due. A second death within 5 s and 3 s of the same place is a crash loop:
  the video stops, the frame on screen staying, and `failure()` says "the decoder crashed playing it".
- **One worker per playback** (8): started by `Player.play` on a thread of its own, so `play` still returns at once;
  ended a moment after `close`, once its decoder has closed and let go of the memory (its `SHUT`), or 5 s on if it
  has not.

### Decided in the building, step 3

- **A clip is played from its file.** `VideoView.play(Clip)` used to wrap the open clip in a `Footage` in the
  application. A clip cannot cross, so its file is played in the worker, at the clip's size and with no sound, as
  before (`Footage.SILENT`, named `footage-silent`), and the clip is closed at once.
- **A worker's first bytes are a preamble**, and the application reads past anything before it (into the log): a JVM
  prints to its standard output before `main` runs (JFR's "Started recording"), which the first profile run read as a
  frame of 1.5 GB. A JVM worker also sends its own logging to standard error (`-Xlog`).
- **A worker pacing frames holds a fine timer** (`dev.vexelray.os.FineTimer`, vexelray-os): on Windows a process with no
  window has its timer requests ignored, as a window's are not; the worker opts out of that throttling and asks for
  1 ms as a window does.
- **`vexelray.codec.worker.jvmArgs`** gives a JVM worker more options (a profiler), not passed on as a property.

## Packaging (step 4)

- **`vexelray-codec-worker -Pnative`** builds `target/vexelray-decoder.exe`: `WorkerMain` with every codec module, a
  GUI-subsystem program (so an application with no console starting it opens no console window; its pipes are still
  its standard input and output), imagelib linked in as Rasterware links it. It lays `target/` out as an install is
  (`ffmpeg/` beside it), and `install` attaches the executable to the module's artifact (type `exe`, classifier
  `windows-x86_64`), so an application copies it from Maven beside its own executable. MSVC's environment is needed
  (vcvars64, or Rasterware's `native-build.cmd`).
- **A native worker is given the decoders' system properties** on its command line (`-Dvexelray.sound=...`), which a
  native image parses as a JVM would.
- **An application ships it beside its executable**, `installer.json` naming it as one more native binary
  (`{ "name": "vexelray-decoder", "source": ".../vexelray-decoder.exe" }`); vexelray-installer needs no change for it.
  Rasterware's own packaging change is its owner's (FN-47); what it needs is written down for them.
- **Linux, 2026-11-26**: `vexelray-codec-worker -Pnative-linux install` builds `target-linux/vexelray-decoder` and
  attaches it as type `bin`, classifier `linux-x86_64`; `vexelray-dist/build.sh` builds it after the codec, as
  `build.cmd` does the exe. No linker options: imagelib has no static library on Linux, and its `libimagelib.so` is a
  resource of the image, extracted at the first decode as from the jar. Rasterware's `native-linux` profile copies it
  beside `pix` (and sets its executable bit, which a copy from Maven loses); its `installer.json` ships it.

## Decided in the building: the worker

- **The worker's code is the codec's, so its executable is built here**, in `vexelray-codec-worker`, not in
  ffmpeg-wrapper as FN-47 first placed it: the worker runs `Footage`, `Movie` and the `Player`'s pacing, which sit above
  ffmpeg-wrapper, so ffmpeg-wrapper cannot build it without a cycle.
- **It ships beside the application's executable, as `vexelray-decoder(.exe)`**, not inside the `ffmpeg` folder. From
  there ffmpeg-wrapper's loader finds `ffmpeg/` beside it exactly as the application's would, and imagelib is linked in
  as Rasterware links it, so no loader changes. An application's packaging copies it there (step 4).
- **On a JVM the worker is a JVM** on the application's own class path (`WorkerCommand`): tests, `mvn exec` and an IDE
  run need no executable. It starts and shakes hands in about 130 ms (the native image: 17 ms, median of 15), and
  extracts the natives again; an application ships the native image. Its crash reports go to the temporary folder, with no core dump.
- **A worker never outlives its application**: it ends when its standard input does.
- **Only what can be handed on is shared** (2026-11-26, the first Linux run): `Playback` lends a feed, shares its
  staging and the heard ring only where `Section.handedOn()`; elsewhere the worker is told the feed is not shareable,
  and frames cross by copy, as for a device that imports no host memory. Before, it asked `Feed.shareable()` alone,
  which says what the device imports and not what the OS can hand on, and on Linux every video failed at the lend.
- **Linux hands sections on with `SCM_RIGHTS`** (2026-11-26), chosen over opening `/proc/<pid>/fd/<n>` and over
  `pidfd_getfd`: both need the sharer to keep its descriptor until the other has it, which `share`'s contract (from
  Windows' `DuplicateHandle`) does not ask, and `Out.blob` closes its own at once; and a number reused in between would
  map the wrong file. `share` sends the descriptor to the other process's socket (`vexelray-section-<pid>`, abstract
  namespace) with a random token and returns the token; `Section.adopt` receives the descriptor that token names
  (`SharedMemory.receive`). Each process listens from `Section.ready`, which `Worker.start` and `WorkerMain` call
  before the handshake, and takes descriptors only from its own user. Sections are sealed against shrinking and
  growing, and only a sealed section is mapped, as far as it is long: unsealed, a worker could shrink one and the
  application would die of SIGBUS at its next read, which the worker is there to prevent (tried on Linux 7.0).
- **A worker started after a death stages the decoder again** (found by that run): a feed staged but not lent, by the
  worker that died, left the next one's decoder making RGBA, the wrong size for the staging, and every frame was
  dropped with nothing said. `Playing.open` now asks the decoder for its planes and stages them again, which the feed
  refuses if they differ. Only a copied feed reaches this; the lent one already decoded into it again.

## Decoding on the GPU

The playback worker decodes H.264, HEVC, AV1 and VP9 on the GPU the application draws with, through Vulkan Video's
fixed-function decoders (FFmpeg 8.1.3's Vulkan hwaccels, ffmpeg-wrapper's `Ffmpeg.openOnGpu`), and the application
shows each frame from the decoder's own image: no copy on the CPU or on the GPU. Everything else, and anything the GPU
will not or cannot decode, stays on the CPU as before, and the view never learns which ran. vexelray-gui's
`docs/plans/device-feed.md`, open question 5, has the design and its decisions; this is the codec's part.

**The application's choice.** `Player.gpuDecoding(false)` is "decode on the CPU only": every video opened after it is
decoded on the CPU. `true` is the default. It is read when a video is opened (`Player.play`), so the next video follows
a change and one playing goes on as it began; an application's preferences call it at any time, from any thread. Not a
system property.

**How a video comes to be decoded on the GPU.**

1. `Playback` names the application's GPU in the playback's open message (`PlayerWire.Open.gpu`: the device's device
   and driver UUIDs, `Feed.deviceUuids`), when the application allows it, the feed's device can import a decoder's
   images (`Feed.importsImages`) and lend memory too, and this is the playback's first worker: one started after a
   death decodes on the CPU, since the GPU's decoder may be what died.
2. `Footage.decodeInto` starts the CPU at once, into lent memory as before, and opens the file again on the GPU on a
   thread of its own (`Ffmpeg.openOnGpu`: a Vulkan device of the worker's own on the same GPU, most of a second). The
   GPU's first frame is decoded there; only then is the feed staged for images (`Lender.stageImages`), and the decoder
   moves to the GPU at its next frame, seeking it to where the CPU was. Frames kept in lent memory meanwhile go, and are
   made again on the GPU when wanted; those already handed over are shown as they are.
3. Each frame on the GPU is kept by reference (`Video.keep`); the first time its image's id is met, the image is
   described (`Video.describe`: its creation, its one video profile, its memory and timeline semaphore as handles of the
   worker's) and the application imports it (`PlayerWire.IMPORT_IMAGE`): `Playback` takes the handles out of the worker
   itself (`dev.vexelray.os.Handles`) and the feed checks every number against its device before making anything. Then
   the frame is handed over as the image's key and the value its decode signals (`HAND_OVER_IMAGE`). Keys are the
   worker's, offset by `Playback` per worker, so a worker started after one died never meets an image of the one before.
4. The token goes back through the feed's `reclaim` once no frame reads the image for the slot, as a lent block's does,
   and the worker releases its reference; the decoder writes the image again only once nothing refers to it.

**The CPU whenever the GPU fails, per video, said once in the log**:

| What fails | Where | What the log says |
| --- | --- | --- |
| No GPU offered (CPU only, a device that cannot import, a worker after a death) | `Playback` | nothing: the CPU, as before |
| No GPU with those UUIDs, no video queue, no sharing, no unified layouts | `Ffmpeg.openOnGpu` | `... is decoded on the CPU: the GPU's decoder will not: <why>` |
| A codec not among the four (MPEG-4, VP8, ...) | `Ffmpeg.openOnGpu` | the same |
| A profile or size its decoder does not take (4:4:4, ...) | the GPU's first frame | the same |
| An image the application refuses | the first frame in it | `... goes on decoding on the CPU from <time>: ...` |
| An error mid-stream | the frame it happens on | the same, from the frame it was at |

### Decided in the building, decoding on the GPU

- **Pictures in `GENERAL` throughout**, with `VK_KHR_unified_image_layouts` for video, because NVIDIA decodes into its
  DPB only: a frame shown is still the decoder's reference, and nothing outside FFmpeg may change its layout. A GPU
  without unified layouts for video decodes on the CPU. ffmpeg-wrapper's `vulkan-decode-export.patch` has the FFmpeg
  side.
- **The CPU first, the GPU from its first frame** (2 above): opening on the GPU costs most of a second, and a refusal at
  the first frame then never reaches the feed. The feed is always lent memory as well, so the CPU can always take over
  again; the GPU is tried only where the CPU's own layout is one the landing converts (`yuv420p`, `nv12`, and their
  10-bit forms), so a 12-bit stream a GPU could decode is decoded on the CPU.
- **A refused import is an answer, not a fault**: `Playback` ends a worker that says what the feed refuses, but an image
  the device will not import is answered with the reason, and the worker decodes on the CPU.
- **Where it was made to fail, for the witnesses**: `-Dvexelray.codec.gpu.fail=open|first|import|after:N` (passed on to
  the worker as every `vexelray.` property is) makes `Footage` fail the GPU at that point. Nothing else reads it.

### Witnesses, decoding on the GPU

- `vexelray-codec-worker` `GpuDecodeWitnessTest`, on the laptop's RTX 5070 Ti (driver 616.87), every video played by
  `Player.play` in a worker into a device feed with `VK_EXT_external_memory_host` and the import's extensions, each
  frame landed as a window lands it (the image's semaphore waited for in the submission):
  - **Each codec on the GPU, identical to the CPU**: 640 x 360 clips of H.264 (Main), HEVC (Main and Main 10), AV1
    (Main) and VP9 (Profile 0) paused at 1 s, the slot shown landed from the decoder's image, compared with the same
    frame played with `Player.gpuDecoding(false)`: mean absolute difference 0.000 for every 8-bit stream and 0.015
    (of 255) for HEVC Main 10.
  - **Every fallback**, H.264 made to fail as each is (`open`, `first`, `import`, `after:20`): no failure said, forty-five
    frames on, the CPU's frames shown; `after:20` showing the GPU's frames and then the CPU's from where it was.
  - **CPU only**: `Player.gpuDecoding(false)`, every frame the CPU's; turned back on, the next video opened is the GPU's.
  - **What a GPU's decoder does not take**, against `Ffmpeg.openOnGpu` itself: an MPEG-4 Part 2 file is refused at the
    open ("not decoded on the GPU"), a VP9 Profile 1 (4:4:4) file at its first frame ("the GPU's decoder does not take
    vp9 Profile 1, yuv444p"), UUIDs no GPU has at the open ("no GPU here has the device and driver ...").
- **Decoding alone** (`Ffmpeg.openOnGpu`, each frame kept and released, before the feed): 1080p H.264 1,478 fps, HEVC
  Main 10 1,297, AV1 1,265; 720p VP9 1,658. Opening takes 0.7 to 1.6 s, nearly all of it Vulkan making the worker's
  device.
- **What it costs the CPU**: every frame of a 30 s 1080p clip decoded in one process, the process's CPU time per
  frame. H.264: 0.12 ms on the GPU, 5.02 ms on the CPU; HEVC: 0.14 against 4.51; AV1: 0.16 against 4.91 (dav1d). So a
  1080p video at 30 fps costs its worker about 0.004 cores to decode on the GPU, against 0.14 to 0.15 on the CPU.
- **The application, with no frame copy**: the codec's video-player demo, a background run driven by ottermate, the
  1080p H.264 clip, JFR (`settings=profile`, 25 s) in the application and in each worker JVM, with GPU decoding and with
  `--cpu-only` (the demo's flag for `Player.gpuDecoding(false)`). The worker's log says the GPU took over 4 s in. Java
  samples on a frame-copy path: none in either worker; in the application only ottermate's own screenshots
  (`GuiWindow.capture`, a readback the script asked for), in both runs. The HEVC and AV1 clips play in the demo on the
  GPU as well (the log, and a screenshot of the AV1 frame at 5.1 s).
- **The demo's rate.** During those runs (2026-11-23, 19:36 to 19:40) the demo showed only 6 to 9 frames a second,
  decoding on the GPU or the CPU alike, and so did the demo built from the commits before this work; the window's loop
  drew about 3 frames in 10 iterations (ottermate's `meter`). That does not reproduce. Measured again on 2026-11-24,
  background runs driven by ottermate, the demo built from develop with this work: `long-h264.mp4` (1080p) shows 30.0
  fps at 0:06 and 29.9 to 30.0 at 0:14, on the GPU and with `--cpu-only` alike, 242 to 261 frames drawn in 5 s with a
  median gap of 17.0 to 17.2 ms; the same with JFR (`settings=profile`) in the application and the workers, 30.0 fps
  and 252 drawn in 5 s; `clip1080p30.webm` (AV1), 30.0 fps at 0:10 and 0:22, 510 drawn in 10 s; Rasterware on the AV1
  clip, decoding on the GPU, 585 drawn in 10 s. So the low rate was not the code before or after this work, not JFR,
  and not a focus or idle throttle. The likeliest reading, not proven, is contention at the time: the native worker's
  suites and its build ran on this machine at 19:35 and 19:48, and another session's builds and checks ran that evening
  too. A rate measured while other builds run is not evidence either way.

## Witnesses

- `vexelray-codec-process` `WorkerTest`, against real worker processes: values and 3 MB of bytes cross whole both ways;
  a throw is an answer; a worker that exits ends every call waiting on it, saying its exit code; and FN-47's rule with a
  real native crash: six slow requests in flight and one that writes through a wild pointer, the six answered, the
  killer answered as crashed, the next answered by a fresh worker; a missing worker named.
- `vexelray-codec-worker` `Fn46WitnessTest`: FN-46's loop, `Videos.poster(webm, 0, true)` and `Videos.poster(webm, 192)`
  on an AV1 WebM the codec's own recorder wrote, 150 rounds, the worker ended from outside every 50, as a crash would:
  every round answered, 4 workers; run for 2,000 rounds, 4,000 posters and 41 workers. *Not seen:* FFmpeg corrupting
  its heap on its own: 2,000 rounds on one worker (`-Dfn46.killEvery=0`), 4,000 posters, no death. So the crash FN-46
  saw has not been reproduced here, and what is witnessed is a worker's death, by a kill and (`WorkerTest`) by a write
  through a wild pointer, costing nothing but the request it was on.
- `vexelray-codec-worker` `PlaybackWitnessTest`, on the laptop's RTX 5070 Ti with `VK_EXT_external_memory_host`: a
  3 s AV1 WebM played by `Player.play` into a device feed, in a worker of its own; the feed lent and shared; twenty
  frames in, the slot on screen landed from the pages the worker's decoder wrote, and the video's; a pause holds the
  feed's time; a seek and play go on from there; closed, the memory is let go. And the worker killed from outside as a
  crash ends it: thirty frames later another worker is playing it, no failure; killed again near the same place, the
  video stops and says why.
- The codec's whole reactor passes with every decode and every playback in JVM workers (process 7, image 94, video 48,
  audio 16, worker 3, and the rest), `PlayerTest`'s 19 among them, in-process as before; `SoundPlayerTest` plays a
  video with its sound in a worker, compression and meter included.
- **The native executable, against every suite**: `vexelray-decoder.exe` (46 MB) named by `-Dvexelray.codec.worker`,
  the codec's image (94), video (48), audio (16) and worker (3) suites pass with every decode and playback in it, the
  GPU playback witness and FN-46's loop included. It starts and answers its handshake in 17 ms (median of 15; slowest
  34). Building it found two of ffwrap's downcall shapes missing from ffmpeg-wrapper's native-image metadata
  (`ffw_stage_into`, `ffw_kept_place`), which Rasterware's image had by another library's registration of the same
  shapes; ffmpeg-wrapper now registers them itself.
- **The profile** (as device-feed.md step 3 took its own): the codec's video-player demo, a background run driven by
  ottermate, a 1920 x 1080 30 fps AV1 WebM of 30 s (SVT-AV1, a moving pattern), JFR (`settings=profile`) in the
  application and in each worker JVM (`vexelray.codec.worker.jvmArgs`), dumped at 0:27, against the same demo with the
  codec from before this work, in-process. Process CPU, from `jdk.CPULoad`: before, the application 0.77 cores; after,
  the application 0.57, the playback worker 0.23 and the one-off worker 0.02, 0.81 in all, within this machine's
  noise (other sessions were running two applications beside it). Java samples on a frame-copy path
  (`MemorySegment.copy`, `System.arraycopy`, `Footage.pack`, `Playback.copyIn`): none in either process after, none
  before; the one `MemorySegment.copy` sampled in the application after is a native string being read. FFmpeg's own
  threads are native and not sampled by JFR, as before. The rate shown was 19 to 30 fps in both builds, from run to
  run, on this clip and this machine's load at the time; a decode-only loop reads the clip at 1,500 fps, so neither
  build's rate is the decoder's, and the worker does not change it.

## Not yet

- **Not moved to the worker yet**, still in the application's process: `Videos.open` and the `Clip` and `Reel`
  over it (a `VideoView` plays a clip's file in a worker, but `Reel` decodes a clip here); `VideoGlimpses` (a
  timeline's frames under the pointer); `Sounds.open` / `cue` and `Track` (a sound file playing); `Original` and `MaskField` (imagelib, a still at full size and an SVG mask); the recorder
  (`ffmpeg-wrapper-record`, FN-46 found it innocent). Rasterware uses `Sounds.cue`; the others it does not.
- **A crash in a Track** (`Sounds.cue`, which Rasterware uses for a sound file) still ends the application: a
  playing sound is native and should be a worker's as a video is (FN-47, 1); its readouts and transport are
  `Player`'s shape, so `Playback`'s pattern fits, but it is not built.
- **A video's feed in a window on a device that imports no host memory** (MoltenVK, if it does not) is written
  across the pipe (`HAND_OVER_COPY`): one copy per frame there. Not seen; this laptop's device imports it.
- **A request that hangs** (a decoder in an endless loop) is waited on for ever: there is no timeout.
- **macOS**: no sections; not run. (Linux hands sections on since 2026-11-26: see the worker's decisions.)
- **Decoding on the GPU, not seen**:
  - **Linux**: written, not run. FFmpeg's Vulkan build for Linux (`build-in-container.sh`) was never run, the shim's
    opaque-fd export is compiled only there, and the application takes a worker's descriptors with `pidfd_getfd`
    (vexelray-os-linux, Linux 5.6 and the default ptrace scope), which has not run. And the GPU path needs the feed lent
    to the worker as well, for the CPU to take over in, which Linux can since 2026-11-26 (sections handed on). The GPU's
    own descriptors still cross by `pidfd_getfd`, which a Yama ptrace scope of 2 or 3 refuses; they could go over the
    sections' socket instead.
  - **Other GPUs**: only this laptop's NVIDIA RTX 5070 Ti. A GPU without unified image layouts for video, or a device
    with no video queue (llvmpipe, lavapipe), is refused at the open by the shim's own checks, which the witnesses
    exercise only by the made-to-fail open; none was run.
  - **The validation layer**: not run (no Vulkan SDK on this laptop), on the import, the landing or the worker's device.
  - **A real refusal at the first frame through a player** (a profile the GPU's decoder does not take, in a layout the
    landing converts, such as H.264 High 10 on NVIDIA): no such clip could be encoded here, so it is witnessed by the
    made-to-fail first frame through the player, and by a VP9 4:4:4 refusal against `Ffmpeg.openOnGpu` itself.
  - **Posters, slides and thumbnails** stay on the CPU (one-off decodes): only playback decodes on the GPU.
