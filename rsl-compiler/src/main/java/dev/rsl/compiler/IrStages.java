package dev.rsl.compiler;

import com.google.gson.JsonObject;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Json;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** A full compile already owns typed layout placements and final cells. Keep
 * those as the backing store of the two large arrays until a caller actually
 * asks for their JSON trees. On disk the regular IR shape is unchanged. */
final class IrStages extends AbstractMap<String,JsonObject> {
    private final Map<String,JsonObject> stages;
    private final PhysicalSlices.Layout packed;
    private final List<Blueprint.Cell> cells;
    private final Map<String,List<Blueprint.Cell>> localWrites;

    IrStages(Map<String,JsonObject> stages,PhysicalSlices.Layout packed,List<Blueprint.Cell> cells,
             Map<String,List<Blueprint.Cell>> localWrites) {
        this.localWrites=localWrites;
        this.stages=stages;
        this.packed=packed;
        this.cells=cells;
    }
    JsonObject header(String name) { return stages.get(name); }
    @Override public JsonObject get(Object key) {
        var stage=stages.get(key);
        if(stage==null)return null;
        var writes=localWrites.remove(key);
        if(writes!=null)stage.getAsJsonObject("frame").add("localWrites",Json.GSON.toJsonTree(writes));
        if("layout".equals(key) && !stage.has("stamps"))packed.expand(stage);
        if("physical".equals(key) && !stage.has("cells"))stage.add("cells",Json.GSON.toJsonTree(cells));
        return stage;
    }
    @Override public Set<Entry<String,JsonObject>> entrySet() {
        get("structure");
        get("logic");
        get("layout");
        get("physical");
        return stages.entrySet();
    }
    static void write(Map<String,JsonObject> source,Blueprint bp,Path directory,String revision,String jobId)
            throws IOException {
        Files.createDirectories(directory);
        IrStages streamed=source instanceof IrStages data?data:null;
        var written=new WrittenCells();
        for(var item:(streamed==null?source:streamed.stages).entrySet()) {
            String name=item.getKey();
            var stage=item.getValue();
            stage.addProperty("revision",revision);
            if(jobId!=null)stage.addProperty("rootJobId",jobId);
            if("physical".equals(name))stage.add("metadata",bp.metadata().deepCopy());
            else if(stage.has("metadata")) {
                var meta=stage.getAsJsonObject("metadata");
                meta.addProperty("revision",revision);
                meta.add("editPolicy",bp.metadata().get("editPolicy").deepCopy());
            }
            var file=IrFiles.output(directory,name);
            if(streamed==null || !(streamed.localWrites.containsKey(name) || "physical".equals(name) && !stage.has("cells") ||
                    "layout".equals(name) && !stage.has("stamps")))IrFiles.write(file,stage);
            else streamed.write(file,stage,name,written);
        }
    }
    /** Within one publication the structure, logic and physical lists may
     * describe the exact same cells. Keep separate self-contained IR files
     * but encode the array only once. Only the plain stages supply byte
     * ranges. A compressed destination receives them through its encoder. */
    private static final class WrittenCells {
        private List<Blueprint.Cell> prior;
        private Path source;
        private long offset, length;

        void write(com.google.gson.stream.JsonWriter output,WritableByteChannel channel,Path file,
                   List<Blueprint.Cell> rows) throws IOException {
            output.beginArray();
            output.flush();
            if(prior!=null && prior.equals(rows)) {
                try(var in=FileChannel.open(source)) {
                    for(long copied=0;copied<length;) {
                        long n=in.transferTo(offset+copied,length-copied,channel);
                        if(n==0)throw new IOException("Incomplete cell array in "+source);
                        copied+=n;
                    }
                }
            } else {
                var adapter=Json.GSON.getAdapter(Blueprint.Cell.class);
                long start=channel instanceof FileChannel plain?plain.position():0;
                for(var cell:rows)adapter.write(output,cell);
                if(channel instanceof FileChannel plain) {
                    output.flush();
                    offset=start;
                    length=plain.position()-offset;
                    source=file;
                    prior=rows;
                }
            }
            output.endArray();
        }
    }

    private void write(Path file,JsonObject header,String name,WrittenCells written) throws IOException {
        var gson=Json.GSON;
        try(var channel=IrFiles.channel(file);
            var raw=new BufferedWriter(Channels.newWriter(channel,StandardCharsets.UTF_8),65536);
            var output=gson.newJsonWriter(raw)) {
            output.beginObject();
            for(var field:header.entrySet()) {
                output.name(field.getKey());
                if(field.getKey().equals("frame") && localWrites.containsKey(name)) {
                    output.beginObject();
                    for(var member:field.getValue().getAsJsonObject().entrySet()) {
                        output.name(member.getKey());
                        if(member.getKey().equals("localWrites")) {
                            written.write(output,channel,file,localWrites.get(name));
                        } else gson.toJson(member.getValue(),output);
                    }
                    output.endObject();
                } else gson.toJson(field.getValue(),output);
            }
            if("physical".equals(name)) {
                output.name("cells");
                written.write(output,channel,file,cells);
            } else if("layout".equals(name)) {
                output.name("templates");
                gson.getAdapter(IrPipeline.Template[].class).write(output,packed.templates());
                output.name("stamps").beginArray();
                var adapter=gson.getAdapter(IrPipeline.Stamp.class);
                for(var stamp:packed.stamps())adapter.write(output,stamp);
                output.endArray();
            }
            output.endObject();
            output.flush();
            raw.write('\n');
        }
    }
}
