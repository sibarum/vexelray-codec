# The decoder worker: native decoding in a process of its own

Status: **steps 1 and 2 built 2026-11-21** (shared memory for feeds; the worker and every one-off decode).
Playback (step 3) and packaging (step 4) below. The design is Rasterware's FN-47 (`Pix/docs/framework-notes.md`,
"Where the boundary sits"); this says what was built, the decisions taken in the building, and what is not yet seen.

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
| playback, step 3 | the feed, its slots, every transform |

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
  kilobytes at a time; on Linux, where a section cannot be handed on yet, they cross the pipe.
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

## Decided in the building

- **The worker's code is the codec's, so its executable is built here**, in `vexelray-codec-worker`, not in
  ffmpeg-wrapper as FN-47 first placed it: the worker runs `Footage`, `Movie` and the `Player`'s pacing, which sit above
  ffmpeg-wrapper, so ffmpeg-wrapper cannot build it without a cycle.
- **It ships beside the application's executable, as `vexelray-decoder(.exe)`**, not inside the `ffmpeg` folder. From
  there ffmpeg-wrapper's loader finds `ffmpeg/` beside it exactly as the application's would, and imagelib is linked in
  as Rasterware links it, so no loader changes. An application's packaging copies it there (step 4).
- **On a JVM the worker is a JVM** on the application's own class path (`WorkerCommand`): tests, `mvn exec` and an IDE
  run need no executable. It starts in about half a second rather than tens of milliseconds, and extracts the natives
  again; an application ships the native image. Its crash reports go to the temporary folder, with no core dump.
- **A worker never outlives its application**: it ends when its standard input does.

## Witnesses

- `vexelray-codec-process` `WorkerTest`, against real worker processes: values and 3 MB of bytes cross whole both ways;
  a throw is an answer; a worker that exits ends every call waiting on it, saying its exit code; and FN-47's rule with a
  real native crash: six slow requests in flight and one that writes through a wild pointer, the six answered, the
  killer answered as crashed, the next answered by a fresh worker; a missing worker named.
- `vexelray-codec-worker` `Fn46WitnessTest`: FN-46's loop, `Videos.poster(webm, 0, true)` and `Videos.poster(webm, 192)`
  on an AV1 WebM the codec's own recorder wrote, 150 rounds, the worker ended from outside every 50, as a crash would:
  every round answered, 4 workers. *Not seen:* FFmpeg corrupting its heap on its own in those rounds; the longer run is
  noted below when it has been made.
- The codec modules' own suites (image 94, video 48, audio 16) pass with their decodes in a JVM worker.

## Not yet

- **Not moved to the worker yet**, still in the application's process: `Videos.open` and the `Clip`, `Reel` and
  `VideoView` over it; `VideoGlimpses` (a timeline's frames under the pointer); `Sounds.open` / `cue` and `Track` (a
  sound file playing); `Original` and `MaskField` (imagelib, a still at full size and an SVG mask); the recorder
  (`ffmpeg-wrapper-record`, FN-46 found it innocent). Rasterware uses `Sounds.cue`; the others it does not.
- **A request that hangs** (a decoder in an endless loop) is waited on for ever: there is no timeout.
- **Linux**: the worker runs (pipes and a JVM), but sections are not handed to it, so large bytes cross the pipe and a
  feed cannot be lent to it (vexelray-os-api `Section`). Not run there. **macOS**: no sections; not run.
