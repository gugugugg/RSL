import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.core.Blueprint.*;
import dev.rsl.tools.ArchiveTools;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import static dev.rsl.core.Json.obj;
public class CheckArchive {
    static Path out;
    static JsonObject report=obj();
    static void require(boolean b,Object x){if(!b)throw new AssertionError(x);}
    static JsonObject request(Path a, Path b, Object... extra) throws Exception {
        var args=obj(extra);
        args.addProperty("parent",a.toString());
        args.addProperty("child",b.toString());
        return ArchiveTools.call("design_diff",args);
    }
    static void move(Path a, Path b,String label) throws Exception {
        var diff=request(a,b);
        var rows=request(a,b,"section","0,0,0").getAsJsonArray("changes");
        var movement=rows.asList().stream().map(JsonElement::getAsJsonObject).filter(x->"slot".equals(x.get("kind").getAsString())).toList();
        require(movement.size()==1,rows);
        var row=movement.getFirst();
        require(row.get("kind").getAsString().equals("slot") && row.get("change").getAsString().equals("moved"),row);
        require(row.get("fromSlot").getAsInt()==0 && row.get("toSlot").getAsInt()==1 && row.getAsJsonObject("after").get("count").getAsInt()==5,row);
        report.add(label,diff);
    }
    static boolean matches(String part,Pos section,String p,Pos at) {
        return part.equals(p) && section.x()==(at.x()>>4) && section.y()==(at.y()>>4) && section.z()==(at.z()>>4);
    }
    static boolean matches(String part,Pos section,JsonObject obj){
        var p=obj.getAsJsonObject("pos");
        return matches(part,section,obj.get("part").getAsString(),new Pos(
          (int)Math.floor(p.get("x").getAsDouble()),(int)Math.floor(p.get("y").getAsDouble()),(int)Math.floor(p.get("z").getAsDouble())));
    }
    static void sections(Path file,String label) throws Exception {
        var bp=BlueprintIO.read(file);
        try(var archive=BlueprintIO.open(file)){
            var m=archive.manifest();
            int cells=0,ports=0,entities=0,tiles=0;
            var rows=new JsonArray();
            for(var s:m.sections()){
                String part=s.partId(); Pos section=s.section();
                var local=archive.readSection(part,section);
                require(local.cells().equals(bp.cells().stream().filter(c->matches(part,section,c.part(),c.pos())).toList()),"cells "+s);
                require(local.ports().equals(bp.ports().stream().filter(c->matches(part,section,c.part(),c.pos())).toList()),"ports "+s);
                require(local.entities().equals(bp.entities().stream().filter(c->matches(part,section,c)).toList()),"entities "+s);
                require(local.blockEntities().equals(bp.blockEntities().stream().filter(c->matches(part,section,c)).toList()),"tiles "+s);
                require(BlueprintIO.readSection(file,part,section).equals(local.cells()),"old reader "+s);
                if (bp.metadata().has("traceData")) {
                    var full=bp.metadata().getAsJsonObject("traceData");
                    for (var key:List.of("ports","entities","slots")) if(full.has(key)) {
                        var projected=full.getAsJsonArray(key).asList().stream().filter(row->matches(part,section,row.getAsJsonObject())).toList();
                        require(local.traceData().getAsJsonArray(key).asList().equals(projected),key+" sources at "+s);
                    }
                }
                cells+=local.cells().size();ports+=local.ports().size();entities+=local.entities().size();tiles+=local.blockEntities().size();
                rows.add(obj("part",part,"section",section,"cells",local.cells().size(),"ports",local.ports().size(),
                    "entities",local.entities().size(),"blockEntities",local.blockEntities().size(),"traceData",local.traceData().entrySet().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,x->x.getValue().getAsJsonArray().size())),"compression",s.compression(),"blocks",s.blocks()));
            }
            require(cells==bp.cells().size() && ports==bp.ports().size() && entities==bp.entities().size() && tiles==bp.blockEntities().size(),m);
            report.add(label,obj("format",m.formatVersion(),"cells",cells,"ports",ports,"entities",entities,"blockEntities",tiles,"sections",rows));
        }
    }
    static void edits(Path file) throws Exception {
        var base=BlueprintIO.read(file);
        var edits=obj();
        for(String mode:List.of("state","owner","source","reserve","undefined","port","entity","blockEntity","swap","quantity","component","metadata","insert","slotOrigin","entityOrigin","portOrigin")) {
            var cells=new ArrayList<>(base.cells());
            var ports=new ArrayList<>(base.ports());
            var e=base.entities().stream().map(JsonObject::deepCopy).toList();
            var t=base.blockEntities().stream().map(JsonObject::deepCopy).toList();
            var m=base.metadata().deepCopy();
            String kind=mode;
            var cart=e.getFirst();
            var tile=t.getFirst();
            var items=tile.getAsJsonArray("inventory");
            var first=items.get(0).getAsJsonObject();
            switch(mode){
                case "state","source","owner" -> {
                    var c=base.cell("west",new Pos(-24,-14,-31)).orElseThrow();
                    var state=new TreeMap<>(c.state()); var src=new TreeMap<>(c.sources()); String owner=c.owner();
                    if(mode.equals("state"))state.put("delay","4");
                    if(mode.equals("source"))src.put("block",new Source("other.rsl",7,5,10,18,"west.far","actual",List.of("a","b")));
                    if(mode.equals("owner"))owner="west.ext";
                    cells.set(cells.indexOf(c),new Cell(c.part(),c.pos(),c.block(),state,owner,src));
                }
                case "reserve","undefined" -> {
                    kind="cell";
                    var c=base.cell("west",new Pos(-28,-14,-31)).orElseThrow();
                    require(c.block().equals(Blueprint.AIR),c);
                    if(mode.equals("reserve"))cells.set(cells.indexOf(c),new Cell(c.part(),c.pos(),Blueprint.RESERVED,c.state(),c.owner(),c.sources()));
                    else cells.remove(c);
                }
                case "insert" -> {
                    kind="cell";
                    cells.addFirst(new Cell("west",new Pos(-30,-13,-32),Blueprint.RESERVED,Map.of(),"west.extra",Map.of()));
                }
                case "port" -> {
                    var p=ports.getFirst();
                    ports.set(0,new Port(p.name(),p.direction(),p.type(),p.part(),p.pos(),"-X",p.owner(),"group",4,true));
                }
                case "entity" -> cart.getAsJsonObject("nbt").getAsJsonObject("velocity").addProperty("z",0.75);
                case "blockEntity" -> tile.getAsJsonObject("nbt").addProperty("customName","负分节仓库");
                case "swap" -> {kind="slot"; first.addProperty("slot",16); items.get(1).getAsJsonObject().addProperty("slot",4);}
                case "quantity" -> {kind="slot"; first.addProperty("count",3);}
                case "component" -> {kind="slot"; first.getAsJsonObject("components").addProperty("minecraft:max_stack_size",32);}
                case "slotOrigin","entityOrigin","portOrigin" -> {
                    if(!m.has("traceData"))continue;
                    kind="source";
                    String field=mode.equals("slotOrigin")?"slots":mode.equals("entityOrigin")?"entities":"ports";
                    var record=m.getAsJsonObject("traceData").getAsJsonArray(field).get(0).getAsJsonObject();
                    record.getAsJsonObject("source").addProperty("file","other.rsl");
                }
                case "metadata" -> m.addProperty("seed",2147483647L);
            }
            var bp=new Blueprint("edit-"+mode,base.designId(),base.profileId(),base.name(),base.parts(),cells,ports,e,t,m);
            Path target=out.resolve(mode+".rsbp");
            BlueprintIO.write(target,bp,file);
            require(BlueprintIO.read(target).equals(bp),"roundtrip "+mode);
            var changes=request(file,target).getAsJsonArray("changes");
            if(!mode.equals("swap"))require(changes.size()==1,mode+" "+changes);
            for(var node:changes){var change=node.getAsJsonObject(); if(mode.equals("swap")&& change.get("kind").getAsString().equals("order"))continue;
                require(change.get("kind").getAsString().equals(kind),mode+" "+change);}
            if(mode.equals("swap"))require(changes.asList().stream().filter(v->v.getAsJsonObject().get("change").getAsString().equals("moved")).count()==2,changes);
            if(!mode.equals("metadata"))require(changes.equals(request(file,target,"part","west","section","-2,-1,-2").getAsJsonArray("changes")),"local "+mode);
            require(request(file,target,"part","vault","section",List.of(-2,-1,-2)).getAsJsonArray("changes").isEmpty(),"off-target "+mode);
            edits.add(mode,changes);
        }
        require(BlueprintIO.read(file).equals(base),"mutated parent");
        report.add("edits",edits);
    }
    public static void main(String[] args)throws Exception {
        out=Path.of(args[0]); Files.createDirectories(out);
        Path seam=Path.of(args[1]), old=Path.of(args[2]), relocated=Path.of(args[3]), modern=Path.of(args[4]), updated=Path.of(args[5]);
        move(old,relocated,"g18v1"); move(modern,updated,"g18v2");
        sections(old,"old"); sections(modern,"new"); sections(seam,"project");
        var upgrade=out.resolve("upgrade.rsbp");
        BlueprintIO.write(upgrade,BlueprintIO.read(old),old);
        require(BlueprintIO.read(old).equals(BlueprintIO.read(upgrade)),"migration");
        require(request(old,upgrade).getAsJsonArray("changes").isEmpty(),"migration diff");
        if(args.length>6)sections(Path.of(args[6]),"oldSpace");
        edits(seam);
        if(args.length>7){
            var changed=Path.of(args[7]);
            var localChanges=request(seam,changed,"part","west","section","-2,-1,-2");
            var delta=localChanges.getAsJsonArray("changes");
            require(delta.size()==1 && delta.get(0).getAsJsonObject().get("sourcePath").getAsString().equals("west.far.tail"),delta);
            require(request(seam,changed,"part","vault","section","-2,-1,-2").getAsJsonArray("changes").isEmpty(),"other part");
            report.add("compiledTail",localChanges);
        }
        var damaged=out.resolve("missing-other-section.rsbp");
        Files.copy(seam,damaged,StandardCopyOption.REPLACE_EXISTING);
        String omit;
        try(var reader=BlueprintIO.open(damaged)){
            omit=reader.manifest().sections().stream().filter(s->s.partId().equals("vault")&&s.blockEntities()!=null).findFirst().orElseThrow().blockEntities().file();
        }
        try(var fs=FileSystems.newFileSystem(damaged)){Files.delete(fs.getPath("/"+omit));}
        var argsLocal=obj("blueprint",damaged.toString(),"part","west","section",obj("x",-2,"y",-1,"z",-2));
        var local=ArchiveTools.call("blueprint_read",argsLocal);
        require(local.getAsJsonArray("cells").size()==18&&local.getAsJsonArray("blockEntities").size()==2,"partial");
        require(request(seam,damaged,"part","west","section","-2,-1,-2").getAsJsonArray("changes").isEmpty(),"local diff");
        try{BlueprintIO.read(damaged);throw new AssertionError("full took damaged archive");}
        catch(java.io.IOException ex){require(ex.getMessage().contains(omit),ex);
            report.add("lazy",obj("omitted",omit,"localRead","ok","localDiff","unchanged","fullRead",ex.getMessage()));}
        Json.write(out.resolve("checks.json"),report);
        System.out.println("PASS "+report.keySet()+" "+report.getAsJsonObject("edits").keySet());
    }
}