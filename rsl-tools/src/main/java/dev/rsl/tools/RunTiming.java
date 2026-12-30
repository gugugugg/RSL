package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.Json;
import java.io.IOException;
import java.nio.file.*;

import static dev.rsl.core.Json.obj;

/** Offsets in the coordinator's monotonic clock. Never add these to a child JVM's local durations. */
final class RunTiming implements AutoCloseable {
    private final long start=System.nanoTime();
    private final Path dir;
    private final JsonObject marks=new JsonObject();
    private final JsonArray trials=new JsonArray();
    private final JsonObject record;
    private long elapsed;

    RunTiming(Path dir,String mode) {
        this.dir=dir;
        record=obj("runId",dir.getFileName().toString(),"mode",mode,"clock","coordinator nanoTime",
                "origin","memberStart","sealed",false);
        record.add("offsetNs",marks);
        record.add("trials",trials);
    }
    void mark(String name) { marks.addProperty(name,System.nanoTime()-start); }
    void mark(JsonObject trial,String name) {
        trial.getAsJsonObject("offsetNs").addProperty(name,System.nanoTime()-start);
    }
    JsonObject trial(int index,String id) {
        var item=obj("trialIndex",index,"trial",id,"offsetNs",new JsonObject());
        trials.add(item);
        mark(item,"prepareStart");
        return item;
    }
    void bytes(String field,Path file) throws IOException { record.addProperty(field,Files.size(file)); }
    void measured(long advanced) { record.addProperty("advancedGt",advanced); }
    double sealed() {
        elapsed=System.nanoTime()-start;
        marks.addProperty("reportReady",elapsed);
        record.addProperty("sealed",true);
        return elapsed/1e6;
    }
    @Override public void close() {
        if (!Files.isDirectory(dir)) return;
        record.addProperty("elapsedMs",(elapsed==0?System.nanoTime()-start:elapsed)/1e6);
        try {
            Json.write(dir.resolve("timing.json"),record);
        } catch (IOException missing) {
            System.err.println("Missing run timing: "+missing);
        }
    }
}
