package dev.rsl.engine;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonWriter;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import dev.rsl.core.Scenario;
import dev.rsl.core.Semantics;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

/** A port-scoped logic run can spool internal electrical changes as they happen.
 * The main event sequence still includes drivers, taps and storage. An internal
 * row follows publicSeq public events, so the original interleave is retained. */
final class LogicTrace implements Closeable {
    private static final String FILE="internal-events.jsonl.gz";
    private final BufferedWriter stream;
    private final StringBuilder row=new StringBuilder(384);
    private char[] text=new char[384];
    private final Map<String,String> labels=new HashMap<>();
    private final Path file;
    private final JsonArray bulbs=new JsonArray();
    private long count;

    static LogicTrace open(Path out, Blueprint bp, Scenario scenario) throws IOException {
        if(!Semantics.isV4(Semantics.revision(scenario.dependencies())) || scenario.trials().size()!=1)return null;
        var contracts=bp.metadata().getAsJsonArray("logicContracts");
        var layout=bp.metadata().getAsJsonObject("logic");
        if(layout==null || !layout.has("clock") || contracts==null || contracts.size()!=1)return null;
        var model=contracts.get(0).getAsJsonObject();
        if(!model.get("instance").getAsString().isEmpty()) {
            // A wrapper can expose a single named clocked implementation.
            // Save/reopen still requires the root model and its own clock.
            if(scenario.conditions().has("logicWorld") || !model.has("clock") ||
                    !model.get("instance").equals(layout.get("instance")))return null;
        }
        // Large circuits would retain a copy of all port values on every
        // internal wire change. Keep the full trace opt-in for these layouts.
        String mode=System.getenv("RSL_LOGIC_TRACE");
        if(!scenario.conditions().has("logicWorld") && ("full".equals(mode) ||
                !"split".equals(mode) && !layout.has("planes") && !layout.has("fabric")))return null;
        return new LogicTrace(out);
    }

    private LogicTrace(Path out) throws IOException {
        file=out.resolve(FILE);
        stream=new BufferedWriter(new OutputStreamWriter(
                new GZIPOutputStream(Files.newOutputStream(file),65536),StandardCharsets.UTF_8),65536);
    }

    void snapshot(NativeWorlds worlds,String phase) {
        for(var layout:worlds.levels.values())layout.observeStorage(bulbs,phase);
    }

    JsonObject storage(String phase) throws IOException {
        var state=new JsonObject();
        for(var entry:bulbs) {
            var row=entry.getAsJsonObject();
            if(!phase.equals(row.get("phase").getAsString()))continue;
            var key=row.get("part").getAsString()+"/"+Json.GSON.fromJson(row.get("world"),Pos.class).key();
            if(!row.has("observedLit") || state.has(key))throw new IOException("LOGIC_WORLD_STORAGE "+key);
            state.add(key,row.get("observedLit"));
        }
        if(state.isEmpty())throw new IOException("LOGIC_WORLD_STORAGE "+phase);
        return state;
    }

    private String quoted(String value) { return labels.computeIfAbsent(value,key->Json.GSON.toJson(key)); }

    void internal(int publicSeq,int gt,String phase,String stage,String kind,String dimension,long nativeTime,
                  int actionSeq,Pos world,String part,String block,Integer before,Integer after) {
        try {
            // All text values come from a small vocabulary of block, part and
            // event names. Let Gson escape each label once, then append only
            // decimal integers and those quoted values to the fixed JSON row.
            row.setLength(0);
            row.append("{\"gt\":").append(gt).append(",\"phase\":").append(quoted(phase))
                    .append(",\"stage\":").append(quoted(stage)).append(",\"kind\":").append(quoted(kind))
                    .append(",\"dimension\":").append(quoted(dimension)).append(",\"nativeTime\":").append(nativeTime)
                    .append(",\"actionSeq\":").append(actionSeq).append(",\"world\":{\"x\":").append(world.x())
                    .append(",\"y\":").append(world.y()).append(",\"z\":").append(world.z()).append('}');
            if(part!=null)row.append(",\"part\":").append(quoted(part));
            row.append(",\"block\":").append(quoted(block));
            if(before!=null)row.append(",\"before\":").append(before.intValue());
            if(after!=null)row.append(",\"after\":").append(after.intValue());
            row.append(",\"publicSeq\":").append(publicSeq).append('}');
            if(text.length<row.length())text=new char[row.capacity()];
            row.getChars(0,row.length(),text,0);
            stream.write(text,0,row.length());
            stream.newLine();
            count++;
        } catch(IOException e) { throw new UncheckedIOException(e); }
    }

    /** Keep a single embedded payload, even if the spool is too large to hold
     * alongside a second Base64 copy and the live world. */
    void writeReport(Writer output,Map<String,Object> report,int warmup) throws IOException {
        var json=Json.GSON.newJsonWriter(output);
        json.beginObject();
        for(var field:report.entrySet()) {
            json.name(field.getKey());
            Object value=field.getValue();
            if(value==this)writeDescription(json,output,warmup);
            else if(value==null)json.nullValue();
            else Json.GSON.toJson(value,value.getClass(),json);
        }
        json.endObject();
        json.flush();
    }

    private void writeDescription(JsonWriter json,Writer output,int warmup) throws IOException {
        json.beginObject().name("format").value("rsl.logicTrace/1").name("eventScope").value("ports+storage")
                .name("storage");
        Json.GSON.toJson(bulbs,json);
        json.name("internal").beginObject().name("file").value(FILE).name("count").value(count)
                .name("sequence").value("after publicSeq in file order").name("setupGtOffset").value(-warmup)
                .name("encoding").value("gzip+base64");
        // Write one complete member between ordinary fields. JsonWriter
        // only accepts a whole String. Unwrapped Base64 has no JSON escapes
        // and full triples introduce no intermediate padding.
        json.flush();
        output.write(",\"payload\":\"");
        var encoder=Base64.getEncoder();
        byte[] buffer=new byte[3*16384];
        try(var input=Files.newInputStream(file)) {
            int n;
            while((n=input.readNBytes(buffer,0,buffer.length))!=0)
                output.write(encoder.encodeToString(n==buffer.length?buffer:Arrays.copyOf(buffer,n)));
        }
        output.write('"');
        json.name("snapshots").value("port events and sampling boundaries only").endObject().endObject();
    }

    @Override public void close() throws IOException { stream.close(); }
}
