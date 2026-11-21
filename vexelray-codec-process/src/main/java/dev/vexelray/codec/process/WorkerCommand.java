package dev.vexelray.codec.process;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * How a decoder worker is started, decided once per process:
 *
 * <ol>
 *   <li>{@code -Dvexelray.codec.worker=<executable>}, when set: that executable, whatever this process is.</li>
 *   <li>In a native image: {@value #NAME} beside this executable, with this executable's extension (so
 *       {@code vexelray-decoder.exe} beside {@code pix.exe}). There it finds the {@code ffmpeg} folder and every other
 *       native library as the application does. Missing, it is named in the error, and nothing plays: there is no
 *       decoding in the application's own process to fall back on (Rasterware's FN-47, 4).</li>
 *   <li>On a JVM (a test, {@code mvn exec}, an IDE): this JVM's {@code java}, on this JVM's class path, running
 *       {@link WorkerMain}, with the system properties a decoder reads passed on. Slower to start (a JVM, then the
 *       natives extracted again), and only for a JVM: an application ships the native image.</li>
 * </ol>
 */
final class WorkerCommand {

    /** The property that names a worker executable outright. */
    static final String PROPERTY = "vexelray.codec.worker";
    /**
     * More options for a worker on a JVM, space-separated: a profile of the worker ({@code -XX:StartFlightRecording=
     * filename=worker-%p.jfr}), a debugger. Not passed on as a property.
     */
    static final String JVM_ARGS = "vexelray.codec.worker.jvmArgs";
    /** The worker's executable's name, without an extension. */
    static final String NAME = "vexelray-decoder";
    /** System properties a worker on a JVM is given as this process has them: what decoders and probes read. */
    private static final List<String> PASSED_ON = List.of("vexelray.", "ffmpeg.", "imagelib.", "probe.", "sibarum.");

    private WorkerCommand() {
    }

    /** The command line that starts a worker, or {@link WorkerUnavailable} saying what is missing. */
    static List<String> resolve() {
        String named = System.getProperty(PROPERTY);
        if (named != null && !named.isBlank()) {
            Path exe = Path.of(named);
            if (!Files.isRegularFile(exe)) {
                throw new WorkerUnavailable("the decoder worker " + exe + " (-D" + PROPERTY + ") is not there");
            }
            return executable(exe);
        }
        if ("runtime".equals(System.getProperty("org.graalvm.nativeimage.imagecode"))) {
            Path self = ProcessHandle.current().info().command().map(Path::of).orElse(null);
            if (self == null || self.getParent() == null) {
                throw new WorkerUnavailable("cannot tell where this executable is, to find " + NAME + " beside it");
            }
            String own = self.getFileName().toString();
            int dot = own.lastIndexOf('.');
            Path exe = self.getParent().resolve(NAME + (dot > 0 ? own.substring(dot) : ""));
            if (!Files.isRegularFile(exe)) {
                throw new WorkerUnavailable("the decoder worker is missing: " + exe
                        + " (it is installed beside the application; reinstall it)");
            }
            return executable(exe);
        }
        return jvm();
    }

    /** This JVM's {@code java} running {@link WorkerMain} on this JVM's class path. */
    private static List<String> jvm() {
        List<String> c = new ArrayList<>();
        c.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        c.add("--enable-native-access=ALL-UNNAMED");
        c.add("-Xshare:auto");
        // A worker that dies in native code is expected: its crash report goes with the temporary files, and no core.
        c.add("-XX:-CreateCoredumpOnCrash");
        c.add("-XX:+DisplayVMOutputToStderr");
        // Standard output is the channel's alone: the JVM's own logging (a profiler's "Started recording", a warning)
        // goes to standard error, or it would be read as a frame.
        c.add("-Xlog:disable");
        c.add("-Xlog:all=warning:stderr");
        c.add("-XX:ErrorFile=" + Path.of(System.getProperty("java.io.tmpdir"), NAME + "-hs_err_pid%p.log"));
        c.addAll(passedOn());
        String more = System.getProperty(JVM_ARGS, "").strip();
        if (!more.isEmpty()) {
            c.addAll(List.of(more.split("[ \\t]+")));
        }
        c.add("-cp");
        c.add(System.getProperty("java.class.path"));
        c.add(WorkerMain.class.getName());
        return c;
    }

    /**
     * The system properties a decoder reads, as this process has them, as {@code -Dkey=value} arguments: a JVM takes
     * them before its main class, and a native image parses them from its command line as well.
     */
    private static List<String> passedOn() {
        List<String> c = new ArrayList<>();
        for (Map.Entry<Object, Object> e : System.getProperties().entrySet()) {
            String k = String.valueOf(e.getKey());
            if (!k.equals(PROPERTY) && !k.equals(JVM_ARGS) && PASSED_ON.stream().anyMatch(k::startsWith)) {
                c.add("-D" + k + "=" + e.getValue());
            }
        }
        return c;
    }

    /** An executable, with the properties passed on. */
    private static List<String> executable(Path exe) {
        List<String> c = new ArrayList<>();
        c.add(exe.toString());
        c.addAll(passedOn());
        return c;
    }
}
