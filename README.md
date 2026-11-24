# vexelray-codec

Media files on a VexelRay GUI. A wrapper does the decoding; this is the VexelRay-specific half of each codec: getting
what it decoded onto the GPU and into a tree.

An **optional component**. Applications, demos and the suite apps depend on it. Nothing in `vexelray-framework` or
`vexelray-gui` does, so a binary that shows no pictures links no decoder.

```
mvn install        # build, test, and put it in the local Maven repository
```

Needs the VexelRay stack (through `vexelray-framework`), `imagelib-wrapper` and `ffmpeg-wrapper` installed to the local
repository first. The image, video and audio tests decode for real, so they fail rather than skip when a wrapper's native
library is missing.

## Modules

```
vexelray-codec-image     pictures, through imagelib-wrapper: PNG, JPEG, GIF, WebP, BMP, ICO, TIFF, TGA, PNM, QOI,
                         SVG; animated where the file is.
vexelray-codec-video     videos, through ffmpeg-wrapper: H.264, HEVC, VP9, AV1 and the rest, in MP4, MKV, WebM, MOV
                         and the rest; played on a node, a frame uploaded as each falls due, or as a picture that
                         plays, with its sound.
vexelray-codec-record    windows recorded to AV1, through ffmpeg-wrapper-record: the camera's "Record video to file…".
                         Only an encoder, over an FFmpeg with no decoder in it.
vexelray-codec-audio     sound, through ffmpeg-wrapper: MP3, AAC, FLAC, Vorbis, Opus, WAV and the rest, as one Track
                         played out of the speaker. No GUI type yet.
vexelray-codec-mesh      meshes, in plain Java: OBJ, PLY (ASCII and binary), STL (ASCII and binary) and OFF, read
                         into one Mesh. Geometry only: no GUI type yet.
vexelray-codec-asset     the stack's own asset file, .vxa: meshes, point clouds, volumes, 2D and 3D textures,
                         distance fields, compiled shadelet compositions and looks, in one intrabuf payload.
vexelray-codec-process   decoding in a process of its own: every native decode the codecs above do runs in a decoder
                         worker, so a decoder that crashes costs one file, not the application (docs/decoder-worker.md).
vexelray-codec-worker    the worker as an executable, vexelray-decoder: a native image an application ships beside its own.
```

### vexelray-codec-image

```
dev.vexelray.codec.image        pixels, and no GUI type. Blocking: run on Gui.offload().
  Pictures                      a file, a class-path resource or bytes in hand, at each size asked for, from one
                                decode. A failure is a reason, never an exception.
  Decoded                       what Pictures returns: what the source is, and a Picture per size, or why not.
  Picture                       every frame packed into one RGBA8 sheet, scaled down and never up; or, for a file
                                that plays, its first frame and its Motion.
  Motion                        that a picture is the first frame of a file that plays: its frames, length and loops,
                                and the Source that opens it (a Movie by default; a video's Footage); and whether,
                                fitted, it fills its stage beyond its own pixels (a video does; an animation never).
  Playable                      frames by number, each with its time, made ahead on a thread of their own: what a
                                Player plays. Movie is one; vexelray-codec-video's Footage is another. One may keep
                                a Clock of its own (a video's sound), which the Player then keeps time by.
  Glimpses                      single frames of a file that plays, by time, from a file of their own, the latest ask
                                winning: what a timeline shows under the pointer. Motion.glimpses opens them, for a
                                Source that has them (a video's; an animation's has none).
  Movie                         a file that plays, made a frame at a time on its own thread, each scaled and given
                                its mip chain there; the frames made kept within a budget, so seeking back is cheap.
  Original                      a still at its own full size, any part of which is made at any size: a raster
                                resampled, a vector rasterised again. One at a time: a photograph's is large.
  MaskField                     an SVG mask rasterised finely and made into a signed distance field by vexelray-canvas's
                                DistanceField. One small texture is the shape at any size (Canvas.field).
  Resample                      any ImageFilter (vexelray-canvas), exact at any scale, in linear light, premultiplied.
  Stamp                         which version of a file: the key for anything cached from it.
  Lru                           a cache bounded by weight, least recently used out first.

dev.vexelray.codec.image.gui    on vexelray-gui.
  Textures                      pictures as vexelray-gui Feeds on the tree's device: made once, from any thread,
                                their mips made by the GPU; recent ones kept within a budget, the rest closed once
                                no one holds them. Its Plate shows one on a node and holds it, and the one before,
                                while the node may draw it, fading out included.
  ImageView                     one picture on a node: fitted (never larger than its own pixels, unless it is a
                                vector or a video, which fill the stage: Picture.enlarges), animated, sliding in from
                                the side it came from, over a backdrop (dark, light, checker, magenta, green) for its
                                transparent pixels, and posed by its caller: zoomed, moved and turned (Pose), as
                                visual transforms.
  Player                        a picture that plays, made into a vexelray-gui Feed: the frame contract's producer.
                                Its own thread writes the frames ahead into three slots, stamped, and says the feed's
                                time (Feed.time); a part's asked half shows feed.due(frame). Play, pause, hold, seek,
                                step, loop, volume, mute and compression from any thread, and what its sound was just
                                heard as. No krono and no lock the GUI thread waits on: what replaced 0.1's Playback
                                (step 5 of vexelray-gui's frame-contract.md). positionOf is a seek bar's place. It plays
                                in a decoder worker of its own, writing into the feed's shared memory, so a decoder that
                                crashes costs that video (docs/decoder-worker.md). H.264, HEVC, AV1 and VP9 are decoded
                                by the GPU where it can, each frame shown from the decoder's own image with no copy, the
                                CPU taking over whenever it cannot; Player.gpuDecoding(false) is "decode on the CPU
                                only", for every video opened after it.
  ImageStarter                  for a framework application: Textures, built with the tree.
```

In an application:

```java
@VexelApp(name = "gallery", title = "Gallery", starters = ImageStarter.class)
final class GalleryApp { }

@Configuration
final class Recipes {
    @Provides
    ImageView picture(Gui gui, KronoGui krono, Textures textures) {
        ImageView view = new ImageView(gui, krono, textures, Length.ZERO, Length.ZERO);
        gui.offload().execute(() -> {
            Decoded d = Pictures.resource(Recipes.class, "/splash.svg", 2048);
            if (d.image()) {
                view.show(d.picture());
            }
        });
        return view;
    }
}
```

An application that wants another budget writes its own `@Provides Textures` (`new Textures(gui, budget)`), and
the starter's backs off.

**Pictures are feeds.** `Textures` makes each picture a one-slot `Feed` on the device of the tree it is for
(vexelray-gui's `Seams.feeds`, installed when a window first shows the tree), writes the picture's level 0 into it on
the caller's thread, and the first frame that shows it lands it and makes its mip chain on the GPU. Nothing is posted
to the GUI thread and nothing takes the `GuiApp`, so a picture is on its node the moment it is asked for, and whatever
the caller changes next lands in the same frame. A tree no window has shown (a headless capture, a test) gets its
pictures in the heap instead, and any device that draws them uploads them. A still is a picture (sRGB, read in linear
light, with mips); an animation's sheet and data (`holdData`, for a `MaskField`) are plain, with none.

**Held, then closed.** A node naming a closed feed draws nothing, and one fading it out stops at once, so a feed is
closed only when it is past the budget and nobody holds it; the renderer then frees it once no frame in flight samples
it. Show pictures through a `Textures.Plate` (`textures.plate(node).show(picture, region)`): it sets the node's image
and holds what the node shows and what it showed before, which it may still be fading out, letting go of that one
only when the next is given. `hold` is the bare hold, for a feed that goes somewhere a plate does not.

**A file that plays is a movie, not a sheet.** `Pictures.of(path, ...)` decodes only the first frame of an animated GIF,
WebP or APNG and gives it a `Motion`; `ImageView` shows that frame, and a `Player` plays the file into a feed of three
slots shown over it, so a frame costs a copy and no texture. Its length and size are the file's business: one canvas
is decoded, a few frames are made ahead, and the frames already made are kept up to `Movie.BUDGET`.
`ImageView.playback()` is the transport, the `Player`. Bytes in hand and resources, having no file to play from, are
still packed whole into a sheet. What plays is whatever the motion's `Source` opens, a `Playable`, so a video plays
through the same `Player` (below).

**On the frame contract.** The player paces nothing on the GUI thread: its own thread writes the frames ahead, stamped,
and keeps the feed's time (vexelray-gui's `Feed.time`), and whoever shows the feed picks the frame due in an asked
half: `feed.due(frame)` shown, `feed.next(frame)` answered. `ImageView` and `VideoView` register their own through
`Seams.ask`, the widget library's seam. An application that shows pictures itself does it in its `@Draw`: where the
poster is decoded (a `@Job`), `Player.feed(w, h, firstFrame)` makes the feed with the first frame handed over at
stamp 0, so the answer is already a picture; the view shows it on a node and starts `Player.play(feed, motion)` when
it shows it. Rasterware plays animated GIF, WebP and APNG, and videos, this way. A picture that plays is not mirrored by
a pose: `Node.image(Feed)` takes no region.

### vexelray-codec-video

```
dev.vexelray.codec.video        frames, and no GUI type. Videos blocks: run it on Gui.offload().
  Videos                        a file opened at the size it will be shown, or its poster frame as a Picture (a
                                Decoded, as Pictures gives), a tenth of the way in; or, asked for one that plays, its
                                first frame with a Motion that opens a Footage. A failure is a reason.
  Opened                        what Videos.open returns: the Clip, or why not.
  Clip                          an open file and its decoder, frames scaled down to a side and never up.
  Reel                          a Clip decoded a few frames ahead on a thread of its own. The frame due at a time,
                                the late ones dropped; a seek replaces the queue. Owns and closes the clip.
  Footage                       a Clip as a Playable: frames by number at the stream's rate, each given its mip chain
                                on its own thread, a few ahead and the rest kept within a budget; forward by decoding,
                                anywhere else by an exact seek. What a Player plays a video from. Opens the
                                file's sound too, when there is one and a speaker, and gives it as its Clock.
  Probed, VideoFile             what Videos.probe makes of a file, as values a job can send: a video that plays (its
                                stamp, size, length, rate, whether it has sound), or none and why. Nothing is open.
  VideoGlimpses                 a video's Glimpses: the file opened again, small, its frames made by number on a thread
                                of their own; forward by decoding, anywhere else by an exact seek; the last 64 kept.
  Sound                         (package-private) the sound as that Clock: the time being heard, and by the wall
                                past the sound's end; its volume and compression.

dev.vexelray.codec.video.gui    on vexelray-gui.
  VideoView                     one video on a node, fitted and enlarged to its stage, played by a Player into a feed
                                and shown by its own asked half: play, pause, resume, exact seek, loop, onEnd. A
                                VideoFile plays with its sound; a Clip handed in, its pictures only.
```

An open `Clip` cannot cross the bus, so on 0.2 a `@Job` looks at the file and answers with values, and the view plays
those; its player opens the file again on a thread of its own:

```java
// The job, on the offload lane:
public Looked run(Look l) {
    return new Looked(Videos.probe(path, 1920));      // a Probed: the VideoFile, or why not
}

// The @View that hears it:
@Subscribe
public void looked(Looked l) {
    l.probed().video().ifPresent(view::play);         // view = new VideoView(gui, Length.ZERO, Length.ZERO)
}
```

`demos/video-player` is that application whole, with its keys, and a meter of the frames that reached the screen.

A frame on screen is a slot of the feed, copied to the GPU when it is shown: at 1080p and 30 fps about 250 MB a second
through staging. That works, but it is the cost to watch: open a video at the side it is shown at, not at its own
size. A GPU-side YUV path, uploading planes and converting in the shader, would cut it by more than half and needs
nothing new from the wrapper.

**Or as a picture that plays.** `Videos.poster(path, side, true)` is the video's first frame carrying a `Motion` whose
source is `Footage.SOURCE`, so an `ImageView` plays it exactly as it plays an animated GIF: the `Player`'s transport,
stepping a frame at a time, looping, holding while the window is unfocused, and zoomed and turned with the picture.
One difference: fitted, a video fills its stage, as a player shows it, where a still or a GIF smaller than the stage
is shown at its own size; the motion says so (`Motion.fills`, read through `Picture.enlarges`), so the viewer needs
nothing from this module to tell them apart. A viewer that shows pictures and videos side by side (Rasterware) wants
this; a player with nothing but video can keep `VideoView`.

**With its sound.** A video plays its sound too: `Footage.open` opens the file's sound on the speakers
(`ffmpeg-wrapper`'s `Audio`), and gives it to the `Player` as the playable's own clock (`Playable.clock`). The frames
then follow the sound: the player says the feed's time again from the sound whenever the two drift apart by more than
2 ms, rather than counting time itself, because a speaker plays at its own pace and a picture can always be shown a
little early or late. The sound starts with the first frame, stops with every pause, hold, step and end, and goes
wherever a seek or a loop sends the pictures. Where the sound ends before the pictures, or the device is lost, the
clock runs on by the wall. A file with no sound, or a machine with no sound device, plays silently on the machine's
clock. The system property `vexelray.sound` says where sound goes: `speakers` (the default), `nowhere` (played in real
time to no device, the clock and all: what the build's tests use, so a test run is quiet), or `off`.

**How loud.** `Player.volume` (0 to 1, the file's own level by default) and `Player.muted` set how loud the sound is
heard, through `Playable.Clock.volume` (nothing, for a clock with nothing to hear) to `Audio.volume`; muted, the clock
keeps time all the same. Both are kept while the file is still opening and given to the sound once it is, and
`Player.sounds` says whether there is any to hear, which is what a volume control is shown for. `ImageView.volume`
and `ImageView.muted` give them to the picture playing and to every one shown after it, so a viewer keeps its level
from one video to the next.

**How even.** `Player.compression` and `ImageView.compression` are the night-mode knob, 0 to 1 and 0 by default.
They are kept and handed down the same way, through `Playable.Clock.compression` to `Audio.compression`:
- 0.25 tames only the extremes;
- 0.5 is night mode;
- 1 is deliberately too much.

The clock keeps time exactly as without, so the pictures stay with the sound, and a turn of the knob is heard at once.
`Player.heard` copies what the sound last gave the speaker, through `Playable.Clock.heard`, for a meter. See
*vexelray-codec-audio* below, and `ffmpeg-wrapper`'s README, *Compression*.

### vexelray-codec-record

```
dev.vexelray.codec.record       frames into a file, and no GUI type.
  Recorder                      frames offered from any thread as they are shown, each with its time, encoded to AV1
                                in .mkv or .webm on a thread of its own. Never waits: a few queued, the rest dropped
                                and counted. Recorder.start gives a Started, the recorder or why not.

dev.vexelray.codec.record.gui   on vexelray-gui.
  WindowVideoRecorder           the camera's "Record video to file…": vexelray-gui's WindowRecorder, found through
                                META-INF/services. A window's presented frames, from its presenter's readback buffers,
                                into a Recorder, encoded where the GPU left them.
```

**Only an encoder.** Recording is its own module, apart from `vexelray-codec-video` down to its FFmpeg:
`ffmpeg-wrapper-record`, an FFmpeg built with the AV1 encoders and the Matroska and WebM muxers and nothing else
(14 MB on Windows, against the decoders' 125). An application that records its windows and plays no video carries no
decoder. One that does both (Rasterware, the video player) depends on both modules, and loads both FFmpegs side by side.

A `Recorder` records frames as a window shows them, in AV1, through `ffmpeg-wrapper-record`'s `Recording`:

```java
Recorder.Started s = Recorder.start(Path.of("window.mkv"), screenW, screenH, Recording.Settings.DEFAULT);  // off the loop
if (s.recording()) {
    Recorder rec = s.recorder();
    rec.offer(rgba, windowW, windowH, presentedMicros);       // from the render loop: returns at once
    ...
    rec.close();                                               // off the loop: the queue encoded, the file whole
}
```

It encodes on a thread of its own and keeps at most `Recorder.QUEUE` frames waiting. A frame offered while the
queue is full is dropped and counted, never waited for, because a recorder must not stall what it records. Each
frame keeps the time it was shown, and Matroska keeps that time, so an idle window's pauses last as long as they
did. The size given to `start` is a canvas, and every frame in the file is that size. A frame offered at the
window's size goes at the canvas's top left, unscaled, on black, so a window resized mid-recording stays in one
stream that plays everywhere. Give the canvas the screen's size. The black adds little to the file, but the encoder
works on the whole canvas, so the CPU a recording takes follows the canvas, not the window. The default encoder is SVT-AV1 in real-time mode, which encodes a 1080p frame in about 7 ms on a laptop CPU.
`Settings.withEncoder(HARDWARE)` uses the GPU's AV1 encoder where there is one. A failure ends the recording and
`failure()` says why. It never ends the caller.

**A person records a window from its camera.** With this module on an application's class path, the title bar's
camera becomes a menu: *Take screenshot…*, and *Record video to file…*, which asks where in a save dialog and records
that window until *Stop recording* (in any window's camera menu; the lens is filled while a recording runs). A script
does the same with the automation socket's `record <path.mkv>` and `record stop`. Nothing else is needed: the GUI
finds `WindowVideoRecorder` through `ServiceLoader` (`vexelray-gui-core`'s `WindowRecorder`), and an application
without this module keeps the plain screenshot button.

The frames come from the window's presenter (`vexelray`'s `FrameTap`), each one copied, inside the frame's own command
buffer, into one of three mapped readback buffers. It is handed to the `Recorder` once the GPU has finished it and
encoded from that buffer with no copy in Java, so the render loop never waits. Measured on the video player playing
1080p at 24 fps in a 1280x760 window: 182 frames in 7.3 s, none dropped, and the frame recorded at the moment of a
`shot` matching the screenshot at 38 dB PSNR. The canvas is the usable area of the monitor the window is on. Closing
the window finishes the file, and a killed process leaves one that plays up to about its last second.
`-Dvexelray.record.encoder=hardware` records with the GPU's encoder.

Not yet: the display matrix's **rotation** (phone video shot upright plays on its side), and a **native image**
(FFmpeg is shared libraries, so they would ship beside the executable). See `ffmpeg-wrapper`'s README.

### vexelray-codec-audio

```
dev.vexelray.codec.audio        sound, and no GUI type. Sounds.open and Sounds.probe block: run them on Gui.offload().
  Sounds                        a file opened as a Track, whatever its format. A failure is a reason, never an
                                exception: "not sound", "damaged sound", "no sound device". Sounds.cue returns a Track at
                                once and opens it on a thread of its own; Sounds.probe says what a file is, as values.
  Cued                          what Sounds.open returns: what the file is ("MP3 sound · stereo · 44.1 kHz"), and its
                                Track, or why not.
  Sounded                       what Sounds.probe returns: whether the file is sound, and what it is or why not. Nothing
                                open, so a job can answer with it.
  Track                         the sound, paused at its start: play, pause, seek, volume and compression, its length,
                                the position being heard, and what was just heard, for a meter. Steered from any
                                thread, cued or open; never throws.
```

**A GUI cues a track; it does not open one.** `Sounds.open` blocks, and its `Track` cannot be a job's answer, which
carries values only (vexelray-framework's T2.4). So a GUI does what it does with a video's `Player`: it holds a track
from `Sounds.cue`, which returns at once, and steers it from its own thread. Play, a seek, the volume and the
compression asked before the file is open are kept and given to it once it is; until then `position()` is where it was
sent, `opened()` is false, and a file that never opens says why in `failure()`. A job that only needs to know what a
file is (a viewer reading the folder ahead) asks `Sounds.probe`, which opens the file with no device and closes it.

```java
Track t = Sounds.cue(path);           // at once, on the GUI thread
t.volume(0.8f);
t.play();                             // heard as soon as it is open
```

```java
Cued cued = Sounds.open(Path.of("song.flac"));
if (cued.sound()) {
    try (Track t = cued.track()) {
        t.play();
        long now = t.position();       // the ms being heard
        t.seek(12_500);                // exact, playing or paused
        t.compression(0.5f);           // night mode: dialogue up, explosions down
    }
}
```

**The same sound a video plays.** A `Track` is ffmpeg-wrapper's `Audio`, the one a video's sound already goes through:
decoded on a native thread, mixed to stereo at the speaker's rate, and handed to miniaudio, so the sound never comes
into Java and a garbage collection cannot make it stutter. A file that also has pictures (a video, or an MP3 with its
cover) opens as its sound. `-Dvexelray.sound` says where it goes, as for a video: `speakers`, `nowhere` (the tests) or
`off`.

**Compression is one knob, and should be easy to find.** `compression(amount)` brings dialogue up and explosions
down. The knob moves every setting together, so a GUI shows one control, not a compressor's seven:
- 0.25 only tames the extremes;
- 0.5 is night mode;
- 1 is deliberately too much: everything at one loudness, pumping on every syllable, peaks crushed to −12 dBFS.

Too much is the point. A listener who turns it all the way up hears exactly what it does, and learns to hear it lower
down. It is never harmful: above 0, no sample plays above that setting's ceiling, which is never above 0 dBFS.

It works with true lookahead: the gain comes down before a loud passage or a bang arrives, not after. Nothing is
delayed for it, so `position()` is as it would be without it, and a video stays with its pictures. Turning the knob is
heard at once. How it works, and what it measures, is in `ffmpeg-wrapper`'s README, *Compression*.

**Lost, not thrown.** Should the device go while a track plays, the track logs it, falls silent and holds its
position; every call after is answered from there.

Not yet: a track's **tags** (title, artist, cover), which need the wrapper to say them; **EQ** and
**loudness normalization** between tracks; a **dialogue boost** in the 5.1 mixdown; several sounds **mixed** on one
device, and short sounds played from memory; a meter or a scope over `heard`; and moving
`vexelray-codec-video`'s own `Sound` onto this module.

### vexelray-codec-mesh

```
dev.vexelray.codec.mesh         geometry, and no GUI type. Blocking: run on Gui.offload().
  Meshes                        a file, a class-path resource or bytes in hand, its format told from the bytes. A
                                failure is a reason, never an exception: "malformed OBJ: line 12: ...".
  Loaded                        what Meshes returns: what the source is, and its Mesh, or why not.
  Mesh                          vertices, faces and edges, indexed, as the file has them: polygons of any size, not
                                triangulated, welded or reordered. edges() are the ones the file lists; wireframe()
                                is every distinct edge, faces' sides included, once.
  Attribute                     data on the mesh: a name, a scope, and a fixed number of floats each. Position,
                                normal, uv and color by those names whatever the format calls them; anything else
                                (a PLY property "confidence") by the file's own name.
```

```java
Loaded l = Meshes.of(Path.of("bunny.ply"));
if (l.geometry()) {
    Mesh m = l.mesh();
    float[] xyz = m.positions();                       // three a vertex
    for (int f = 0; f < m.faceCount(); f++) {
        int[] corners = m.face(f);                     // in order around the face
    }
    Attribute normal = m.attribute(Attribute.NORMAL);  // per vertex, or per corner where a vertex has several
}
```

**An attribute has a scope.** `VERTEX`, `CORNER`, `FACE` or `EDGE`: one value per vertex, per face corner (in
`Mesh.corners()` order), per face or per listed edge. OBJ indexes uvs and normals apart from positions, so a seam gives
one vertex two uvs; those land on the corners and the vertex stays one vertex, its edges still shared. Where every face
agrees, they are on the vertex. A colour is in `[0,1]` whatever the file stored; a value the file did not give is
`NaN`.

**As the file says it.** No units, axes or handedness are assumed or converted, since none of these formats records
them. The one change is STL's: it has no shared vertices, so corners that are the same point bit for bit are made one.

Not yet: OBJ groups, objects and materials (read past), PLY list properties other than faces' indices and
`texcoord`, glTF, and a GUI half that draws a `Mesh` through `vexelray-technique-mesh`.

### vexelray-codec-asset

```
dev.vexelray.codec.asset        the asset file, and no GUI type. Blocking: run on Gui.offload().
  Assets                        an Asset written to a file (whole or not at all) or bytes, and read back from a file,
                                bytes in hand or a resource, binary or text. A failure is a reason, never an exception.
  Unpacked                      what Assets.read returns: what the file is, and its Asset, or why not.
  Asset                         the file's root: a name, properties, and a list of each kind of item below.
  MeshData                      a Mesh (vexelray-codec-mesh): indices, and the data on vertices, corners, faces, edges.
  PointCloud                    points and the channels on them.
  Volume                        a regular 3D grid placed in space, and its channels: densities, a signed distance.
  Texture                       2D or 3D, a named texel format, level 0 and any mips.
  DistanceField                 a canvas distance field, one channel kept of the four the GPU gets (or three, or four,
                                for MSDF and MTSDF), packed.
  Shader                        a compiled shadelet composition: SPIR-V per host and stage (ShaderStage), and its
                                manifest (ShadeletInfo, StyleField), against which a look is checked.
  Look                          how an item is drawn: a source, modifiers and painters (ShadeletUse), with their floats.
  Channel                       a named array of numbers of a named type, n to an element.
  Packed                        every array's bytes: raw, deflated, or regrouped by byte and deflated.
```

```java
Asset asset = Asset.builder("ship")
        .property("units", "metres")
        .mesh(MeshData.of("hull", Meshes.of(Path.of("hull.ply")).mesh()))
        .field(DistanceField.ofRgba("badge", field.rgba(), field.inner(), field.spread()))
        .build();
Assets.write(asset, Path.of("ship.vxa"));

Unpacked u = Assets.read(Path.of("ship.vxa"));
if (u.readable()) {
    Mesh hull = u.asset().meshes().getFirst().toMesh();
}
```

**On disk**, a file is eight bytes of signature (`89 56 58 41 0D 0A 1A 0A`: `VXA` between the bytes that catch a
7-bit channel and a line-ending rewrite, as PNG's do) and one intrabuf payload of `Asset`. `Assets.toText` writes the
same asset in intrabuf's text format, for reading and diffing, and `Assets.read` takes either.

**Files outlive the build that wrote them, both ways.** Every schema is intrabuf FULL, so a newer reader opens an older
file (the fields it predates empty) and an older reader opens a newer one (skipping fields it does not know, nested
ones by length). That holds only while schemas grow at the end: a new field or a new kind of item goes last, with
`@Field(since = n)` and the minor bumped, and nothing is removed, reordered or retyped. The module builds release
payloads even at a snapshot version (`-Aintrabuf.snapshot=false`), since a snapshot payload is refused by any build
whose schema differs, which is right for messages and wrong for files. `CompatibilityTest` holds both directions: a
later schema stood in for by `FutureAsset`, and `golden/sampler-1.0.vxa`, the first version's file, which is never
rewritten.

**Vocabularies are names, not enums**: a `Packed` codec, a `Channel` type, a `Texture` format, a `DistanceField` kind.
An enum ordinal a reader does not know fails the whole decode; a name it does not know fails one item, whose `known()`
says so, and the rest of the file reads.

**Packing.** `Packed.of` keeps whichever is smallest of the raw bytes, their deflate, and (for 2-, 4- or 8-byte
elements) their bytes regrouped by position and then deflated, which compresses floats far better than deflate alone.

Not yet: streaming (a file is read whole, so 2 GB at most), sparse volumes, cube-map and array textures, materials and
scenes, and vastir source for shadelets (only compiled compositions and looks).

## Platforms

Every module here is portable Java, and the mesh and asset modules have no native code at all. Native code belongs to the wrappers: `imagelib-wrapper` and `ffmpeg-wrapper` each
bundle their libraries per platform under `natives/<os>-<arch>/` and load the host's. `ffmpeg-wrapper` has Windows
built, Linux scripted and macOS not yet. If a codec ever needs something per OS that its wrapper
cannot carry, it goes in a `vexelray-codec-<kind>-<os>` module per OS (Windows, Linux and macOS from day one, the
unbuilt ones stubs), selected by an OS-activated profile in the *application*, as `vexelray/docs/native-bindings.md`
§3.1 describes, never in this parent.

### In a native image

The decoder's FFM metadata comes with `imagelib-wrapper`'s jar. Linking imagelib in, so the executable is the only
file, is still the application's: see `imagelib-wrapper`'s README, *In a native image*, and `Pix/pom.xml`.
