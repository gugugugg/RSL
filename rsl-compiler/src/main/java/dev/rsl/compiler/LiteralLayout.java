package dev.rsl.compiler;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import dev.rsl.core.*;
import dev.rsl.lang.Ast;
import dev.rsl.route.WorkBudget;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static dev.rsl.core.Json.obj;

/** Expansion checkpoint for a flat sequence of closed, literal writes. Its keys include
 * absolute source positions. A moved assignment must never inherit stale provenance. */
final class LiteralLayout {
    private final Blueprint parent;
    private final JsonArray operations;
    private int reused, reusedCells, rebuilt, rebuiltCells;
    private final JsonArray ranges=new JsonArray();
    private JsonObject current;

    private LiteralLayout(Blueprint parent,JsonArray operations) {
        this.parent=parent;
        this.operations=operations;
    }

    // A direct replay uses the actual published cells as its expansion records.
    // Bind that archive to the independent layout receipt, including its origins.
    static long checksum(Path file) throws IOException {
        var crc=new java.util.zip.CRC32C();
        try(var input=new java.util.zip.CheckedInputStream(Files.newInputStream(file),crc)) {
            input.transferTo(java.io.OutputStream.nullOutputStream());
        }
        return crc.getValue();
    }

    static boolean flat(Blueprint bp) {
        var rows=bp.metadata().getAsJsonArray("operations");
        if(rows==null || rows.isEmpty())return false;
        int next=0;
        for(var item:rows) {
            var row=item.getAsJsonObject();
            if(!row.has("kind") || !"cellbatch".equals(row.get("kind").getAsString()) ||
                    !"strict".equals(row.get("policy").getAsString()) || !row.get("path").getAsString().isEmpty() ||
                    !Blueprint.MAIN.equals(row.get("part").getAsString()) || !row.has("cellStart") ||
                    row.get("cellStart").getAsInt()!=next || !row.has("cellCount") || !row.has("assignments"))return false;
            int count=row.get("cellCount").getAsInt();
            if(count<0 || count>bp.cells().size()-next)return false;
            next+=count;
        }
        return next==bp.cells().size() && bp.ports().isEmpty() && bp.blockEntities().isEmpty() &&
                bp.entities().isEmpty() && !bp.metadata().has("shared");
    }

    // The expansion records and typed cells come from the published candidate.
    // The separate layout file binds the receipt to its compiler, profile and source.
    // These tables are not a source of cells on this path and are never rehydrated.
    static JsonObject header(Path path) throws IOException {
        JsonObject summary=new JsonObject();
        try(var input=new JsonReader(Files.newBufferedReader(path))) {
            input.beginObject();
            boolean templates=false,stamps=false;
            while(input.hasNext()) {
                String key=input.nextName();
                if(key.equals("templates") || key.equals("stamps")) {
                    if(input.peek()!=JsonToken.BEGIN_ARRAY)throw new IllegalArgumentException("IR_MISSING "+key);
                    if(key.equals("templates"))templates=true; else stamps=true;
                    input.skipValue();
                } else if(key.equals("metadata") && input.peek()==JsonToken.BEGIN_OBJECT) {
                    summary.add(key,dependencyMetadata(input));
                } else summary.add(key,JsonParser.parseReader(input));
            }
            input.endObject();
            if(!templates || !stamps || input.peek()!=JsonToken.END_DOCUMENT)
                throw new IllegalArgumentException("IR_MISSING stamps/templates");
        }
        return summary;
    }

    // IrPipeline.check needs the revision and lock. IrDiff.Graph consumes the
    // two sets of requirements and entity origins. Cell sources, physical wires
    // and selected templates are already read from the parent blueprint.
    private static JsonObject dependencyMetadata(JsonReader input) throws IOException {
        var result=new JsonObject();
        input.beginObject();
        while(input.hasNext()) {
            String key=input.nextName();
            switch(key) {
                case "semanticRevision","lock","pendingChecks","obligations" ->
                        result.add(key,JsonParser.parseReader(input));
                case "traceData" -> {
                    var trace=new JsonObject();
                    input.beginObject();
                    while(input.hasNext()) {
                        if(input.nextName().equals("entities"))trace.add("entities",JsonParser.parseReader(input));
                        else input.skipValue();
                    }
                    input.endObject();
                    result.add(key,trace);
                }
                default -> input.skipValue();
            }
        }
        input.endObject();
        return result;
    }

    static LiteralLayout prepare(Blueprint parent,JsonObject saved,Ast.Decl decl,String policy) {
        if(!decl.kind().equals("machine") || !decl.params().isEmpty() || !policy.equals("strict") ||
                decl.body().isEmpty() || !decl.body().stream().allMatch(Ast.CellBatch.class::isInstance))return null;
        var rows=parent.metadata().getAsJsonArray("operations");
        if(!rows.equals(saved.get("operations")))throw new IllegalArgumentException("CANDIDATE_MISMATCH literal operations");
        return new LiteralLayout(parent,rows);
    }

    List<Blueprint.Cell> reuse(JsonObject row,WorkBudget budget) {
        int index=row.get("ordinal").getAsInt();
        if(index>=operations.size())return null;
        var stored=operations.get(index).getAsJsonObject();
        for(var field:row.entrySet())
            if(!field.getValue().equals(stored.get(field.getKey())))return null;
        int start=stored.get("cellStart").getAsInt(), count=stored.get("cellCount").getAsInt();
        int writes=stored.get("assignments").getAsInt();
        if(writes<=0 || writes>count)return null;
        budget.spend(WorkBudget.Kind.VERIFY,count,"recheck literal writes "+index);
        row.addProperty("assignments",writes);
        return parent.cells().subList(start,start+count);
    }

    void record(JsonObject row,boolean hit) {
        int count=row.get("cellCount").getAsInt();
        if(hit) { reused++;reusedCells+=count; }
        else { rebuilt++;rebuiltCells+=count; }
        int index=row.get("ordinal").getAsInt();
        if(current==null || current.get("reused").getAsBoolean()!=hit) {
            current=obj("reused",hit,"firstOperation",index,"cellStart",row.get("cellStart"));
            ranges.add(current);
        }
        current.addProperty("lastOperation",index);
        current.addProperty("cellEndExclusive",row.get("cellStart").getAsInt()+count);
    }

    JsonObject report() {
        return obj("reusedBatches",reused,"expandedBatches",rebuilt,"reusedExpansionCells",reusedCells,
                "expandedCells",rebuiltCells,"ranges",ranges,"checkedWrites",reusedCells+rebuiltCells);
    }
}
