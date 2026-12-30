package dev.rsl.engine;

import com.google.gson.JsonObject;
import dev.rsl.core.Json;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** The clock is local to this server. Observation and game ticks have separate origins. */
final class NativeTiming {
    private final long started=System.nanoTime();
    private final JsonObject marks=new JsonObject();

    void mark(String phase) {
        marks.addProperty(phase,System.nanoTime()-started);
    }

    void finish(Path out) {
        mark("observationEnd");
        var timing=Json.obj("origin","NativeRun","offsetNs",marks,"processId",ProcessHandle.current().pid());
        try {
            switch (java.io.File.separatorChar) {
                case '\\' -> Windows.read(timing);
                default -> {
                    if (Files.isReadable(Path.of("/proc/self/status"))) {
                        for (String line:Files.readAllLines(Path.of("/proc/self/status")))
                            if (line.startsWith("VmHWM:"))
                                timing.addProperty("processPeakResidentBytes",Long.parseLong(line.split("\\s+")[1])*1024);
                        for (String line:Files.readAllLines(Path.of("/proc/self/io"))) {
                            if (line.startsWith("rchar:")) timing.addProperty("processReadBytes",Long.parseLong(line.split("\\s+")[1]));
                            if (line.startsWith("wchar:")) timing.addProperty("processWriteBytes",Long.parseLong(line.split("\\s+")[1]));
                        }
                        timing.addProperty("ioSource","proc/self/io rchar,wchar");
                    }
                }
            }
        } catch (IOException | RuntimeException | LinkageError missing) {
            timing.addProperty("processCountersUnavailable",missing.toString());
        }
        if (!timing.has("processPeakResidentBytes")) timing.addProperty("peakUnavailable",true);
        if (!timing.has("processReadBytes")) timing.addProperty("ioUnavailable",true);
        try {
            Json.write(out.resolve("native-timing.json"),timing);
        } catch (IOException unavailable) {
            System.err.println("Missing native timing: "+unavailable);
        }
    }

    /** These counters include JVM startup through the final write, before server shutdown. */
    private static final class Windows {
        static void read(JsonObject timing) {
            var kernel=com.sun.jna.platform.win32.Kernel32.INSTANCE;
            var process=kernel.GetCurrentProcess();
            var io=new com.sun.jna.platform.win32.WinNT.IO_COUNTERS();
            if (kernel.GetProcessIoCounters(process,io)) {
                timing.addProperty("processReadBytes",io.ReadTransferCount);
                timing.addProperty("processWriteBytes",io.WriteTransferCount);
                timing.addProperty("ioSource","GetProcessIoCounters");
            }
            // PROCESS_MEMORY_COUNTERS begins with two DWORDs, followed by eight SIZE_Ts.
            int width=com.sun.jna.Native.SIZE_T_SIZE;
            int size=8+8*width;
            try (var counters=new com.sun.jna.Memory(size)) {
                counters.setInt(0,size);
                var read=com.sun.jna.NativeLibrary.getInstance("kernel32")
                        .getFunction("K32GetProcessMemoryInfo",com.sun.jna.Function.ALT_CONVENTION);
                if (read.invokeInt(new Object[]{process,counters,size})!=0)
                    timing.addProperty("processPeakResidentBytes",
                            width==8?counters.getLong(8):Integer.toUnsignedLong(counters.getInt(8)));
            }
        }
    }
}
