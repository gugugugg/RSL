package dev.rsl.exchange;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.core.Blueprint.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/** The manifest describes placement only. Blocks and object contents always come from the external files. */
final class ExchangePlacement {
    private ExchangePlacement() {}
    private static final Pattern SPLIT=Pattern.compile("^(.+)\\.part-[0-9]+(\\.[^.]+)$");
    private static final String SUFFIX=".exchange.json";

    static StructureExchange.Import read(Path path,String profile,String dimension,Pos offset) throws IOException {
        path=path.toAbsolutePath().normalize();
        String name=path.getFileName().toString();
        boolean explicit=name.endsWith(SUFFIX);
        var manifest=explicit?path:path.resolveSibling(name+SUFFIX);
        var split=SPLIT.matcher(name);
        if (!explicit && !Files.isRegularFile(manifest) && split.matches())
            manifest=path.resolveSibling(split.group(1)+split.group(2)+SUFFIX);
        if (explicit || dimension==null && offset==null && Files.isRegularFile(manifest)) {
            var placement=Json.read(manifest);
            if (placement.has("exchangeVersion") && placement.get("exchangeVersion").getAsInt()==2)
                return restore(manifest,placement,profile,explicit?null:name,dimension,offset==null?Pos.ZERO:offset);
            if (explicit) throw new IOException("UNSUPPORTED_EXCHANGE_MANIFEST "+manifest);
        }
        var result=StructureExchange.read(path,profile,dimension==null?"minecraft:overworld":dimension,
                offset==null?Pos.ZERO:offset);
        var report=result.report();
        report.addProperty("placement","external");
        if (dimension==null) report.getAsJsonArray("losses").add(Json.obj("kind","DEFAULT_DIMENSION","detail","minecraft:overworld"));
        if (offset==null && "structure_nbt".equals(report.get("format").getAsString()))
            report.getAsJsonArray("losses").add(Json.obj("kind","UNKNOWN_ORIGINAL_OFFSET","detail",Pos.ZERO));
        return result;
    }

    private static StructureExchange.Import restore(Path file,JsonObject manifest,String profile,String selected,
                                                     String dimension,Pos shift) throws IOException {
        boolean lite="litematic".equals(manifest.get("format").getAsString());
        var regions=new LinkedHashMap<String,Map<String,JsonObject>>();
        var ids=new LinkedHashSet<String>();
        var carriers=new HashSet<String>();
        for (var item:manifest.getAsJsonArray("regions")) {
            var row=item.getAsJsonObject();
            var name=row.get("file").getAsString();
            if (selected!=null && !selected.equals(name)) continue;
            String part=row.get("part").getAsString();
            String region=lite?row.get("region").getAsString():Blueprint.MAIN;
            if (regions.computeIfAbsent(name,k->new LinkedHashMap<>()).putIfAbsent(region,row)!=null)
                throw new IOException("DUPLICATE_EXCHANGE_REGION "+name+" "+region);
            ids.add(part);
            if (row.has("carrier") && row.get("carrier").getAsBoolean()) carriers.add(part);
        }
        if (regions.isEmpty()) throw new IOException("NO_EXCHANGE_REGIONS "+file);
        var parts=new LinkedHashMap<String,Part>();
        for (var item:manifest.getAsJsonArray("parts")) {
            var p=Json.GSON.fromJson(item,Part.class);
            if (!ids.contains(p.id())) continue;
            parts.put(p.id(),new Part(p.id(),dimension==null?p.dimension():dimension,p.anchor().add(shift),
                    p.min().add(shift),p.max().add(shift),p.runMin().add(shift),p.runMax().add(shift)));
        }
        if (!ids.equals(parts.keySet())) throw new IOException("MISSING_EXCHANGE_PART "+ids);
        var cells=new ArrayList<Cell>();
        var entities=new ArrayList<JsonObject>();
        var tiles=new ArrayList<JsonObject>();
        var report=manifest.deepCopy();
        report.add("parts",Json.GSON.toJsonTree(parts.values()));
        report.addProperty("placement","manifest");
        report.add("offset",Json.GSON.toJsonTree(shift));
        report.add("files",Json.GSON.toJsonTree(regions.keySet()));
        report.add("regions",new JsonArray());
        if (selected!=null) report.getAsJsonArray("losses").asList().removeIf(node->{
            String part=node.getAsJsonObject().get("part").getAsString();
            return !"*".equals(part) && !parts.containsKey(part);
        });
        for (var entry:regions.entrySet()) {
            var input=file.resolveSibling(entry.getKey()).normalize();
            if (!input.getFileName().toString().equals(entry.getKey()) || !input.getParent().equals(file.getParent()))
                throw new IOException("INVALID_EXCHANGE_FILE "+entry.getKey());
            var table=entry.getValue();
            var first=table.values().iterator().next();
            String parent=first.get("part").getAsString();
            var move=lite?shift:parts.get(parent).min();
            var decoded=StructureExchange.read(input,profile,parts.get(parent).dimension(),move);
            var raw=decoded.blueprint();
            if (!decoded.report().get("format").equals(report.get("format"))
                    || !decoded.report().get("formatVersion").equals(report.get("formatVersion"))
                    || !decoded.report().get("dataVersion").equals(report.get("dataVersion"))
                    || raw.parts().size()!=table.size()) throw new IOException("EXCHANGE_FORMAT_MISMATCH "+input);
            for (Part part:raw.parts()) {
                var row=table.get(part.id());
                if (row==null || !part.min().equals(Json.GSON.fromJson(row.get("offset"),Pos.class).add(shift))
                        || !StructureExchange.size(part.min(),part.max()).equals(Json.GSON.fromJson(row.get("size"),Pos.class)))
                    throw new IOException("EXCHANGE_REGION_MISMATCH "+input+" "+part.id());
                var placement=row.deepCopy();
                placement.add("offset",Json.GSON.toJsonTree(part.min()));
                report.getAsJsonArray("regions").add(placement);
            }
            for (var c:raw.cells()) {
                String id=table.get(c.part()).get("part").getAsString();
                if (carriers.contains(id) && c.block().equals("minecraft:structure_void")) continue;
                cells.add(new Cell(id,c.pos(),c.block(),c.state(),id,c.sources()));
            }
            moveObjects(raw.entities(),table,entities);
            moveObjects(raw.blockEntities(),table,tiles);
            report.getAsJsonArray("losses").addAll(decoded.report().getAsJsonArray("losses"));
        }
        report.addProperty("blocks",cells.size());
        report.addProperty("entities",entities.size());
        report.addProperty("blockEntities",tiles.size());
        report.add("originalCandidateId",report.remove("candidateId"));
        report.add("originalProfileId",report.remove("profileId"));
        var bp=new Blueprint(Json.id("import"),Json.id("physical"),profile,manifest.get("name").getAsString(),
                List.copyOf(parts.values()),cells,List.of(),entities,tiles,Json.obj("exchange",report));
        return new StructureExchange.Import(bp,report);
    }

    private static void moveObjects(List<JsonObject> from,Map<String,JsonObject> table,List<JsonObject> into) {
        for (var item:from) {
            var record=item.deepCopy();
            record.add("part",table.get(item.get("part").getAsString()).get("part"));
            into.add(record);
        }
    }
}
