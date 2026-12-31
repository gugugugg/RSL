package dev.rsl.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.rsl.compiler.IrFiles;
import dev.rsl.core.Blueprint;
import dev.rsl.core.BlueprintIO;
import dev.rsl.core.Json;
import dev.rsl.core.ObservationArchive;
import dev.rsl.core.Pos;
import dev.rsl.core.Semantics;
import dev.rsl.history.TrialArchive;
import dev.rsl.sim.PowerTrace;
import dev.rsl.sim.SourceIndex;
import dev.rsl.space.Transform;

import java.io.IOException;
import java.lang.ref.SoftReference;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.zip.CRC32C;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static dev.rsl.bridge.Bridge.obj;

/** Read an existing physical candidate and its recorded evidence without starting a compiler or game. */
public final class ReadTools {
    private ReadTools() {}

    public static JsonObject call(String op, JsonObject args) throws IOException {
        if (op.equals("trace_read")) return trace(args);
        if (!op.equals("design_query") && !op.equals("source_locate")) throw new UnsupportedOperationException(op);
        if(op.equals("source_locate")) {
            if(args.has("view"))return dev.rsl.tools.LogicLocation.read(args);
            for(String key:List.of("symbol","symbolRef","word","bit","pageRef"))if(args.has(key))
                throw new IllegalArgumentException("INVALID_VIEW "+key+" 需要 view=logic");
        }
        Path file = Path.of(required(args,"blueprint"));
        Blueprint bp = BlueprintIO.read(file);
        var index=new SourceIndex(bp);
        String instance = string(args,"instance","");
        Frame frame = instance.isEmpty() ? null : frame(file,index,instance);
        Blueprint.Port port = args.has("port") ? bp.port(required(args,"port")) : null;
        var result = obj("candidateId",bp.candidateId(),"designId",bp.designId(),"profileId",bp.profileId());
        for(String k:List.of("language","semanticRevision","compiler","compilerBuild","parameters","parameterOrigins","parameterDeclarations","typeArguments"))
            if(bp.metadata().has(k))result.add(k,bp.metadata().get(k));
        var gaps=Semantics.gaps(bp,null);
        if(!gaps.isEmpty()) {
            result.add("warnings",Json.GSON.toJsonTree(gaps));
            result.addProperty("historicalOnly",true);
        }
        if (port!=null) result.add("port",Json.GSON.toJsonTree(port));
        if (frame!=null) {
            result.addProperty("instance",instance);
            result.addProperty("partId",frame.part);
            result.add("transform",Json.GSON.toJsonTree(frame.transform));
            if (index.instance(instance)!=null) result.add("instanceInfo",index.instance(instance));
        }
        if (op.equals("design_query")) return query(index,args,result,instance,frame);
        return locate(index,args,result,frame,port);
    }

    private static String string(JsonObject obj, String key, String fallback) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : fallback;
    }

    private static String required(JsonObject obj, String key) {
        String text = string(obj,key,"");
        if (text.isBlank()) throw new IllegalArgumentException("Missing "+key);
        return text;
    }

    private static void requireSame(JsonObject expected, JsonObject actual, String... fields) {
        for (String key:fields) {
            String left=key.equals("candidateId") && expected.has("fixtureId") ? "fixtureId" : key;
            String right=key.equals("candidateId") && actual.has("fixtureId") ? "fixtureId" : key;
            if (!required(expected,left).equals(required(actual,right)))
                throw new IllegalArgumentException("TRACE_EVIDENCE_MISMATCH Mismatched "+key+" in selected evidence");
        }
    }

    private record Region(String part,String instance,String network,Pos min,Pos max,Frame frame) {
        boolean accepts(SourceIndex index,String partId,String owner,Pos pos) {
            if (!part.isEmpty()&&!partId.equals(part)) return false;
            if (!instance.isEmpty()&&!belongs(owner,instance)) {
                var physical=index.cell(partId,pos);
                if (physical==null || !belongs(physical.owner(),instance)) return false;
            }
            if (!network.isEmpty()&&!index.contains(network,partId,pos)) return false;
            if (min==null) return true;
            Pos v=frame==null?pos:frame.transform.inverse().at(pos);
            return v.x()>=min.x()&&v.x()<=max.x()&&v.y()>=min.y()&&v.y()<=max.y()&&v.z()>=min.z()&&v.z()<=max.z();
        }
        boolean filtered() { return !part.isEmpty()||!instance.isEmpty()||!network.isEmpty()||min!=null; }
        boolean contact(SourceIndex index,JsonObject row) {
            if (!row.has("pos")) return false;
            return accepts(index,string(row,"part",""),string(row,"owner",""),Json.GSON.fromJson(row.get("pos"),Pos.class));
        }
    }
    private static Region region(SourceIndex index,JsonObject args,String instance,Frame frame) {
        String part=string(args,"partId",frame==null?"":frame.part);
        if (!part.isEmpty()) index.blueprint().part(part);
        if (frame!=null&&!part.equals(frame.part)) throw new IllegalArgumentException("Instance belongs to another partition");
        String name=string(args,"network","");
        if (!name.isEmpty()) index.network(name);
        Pos min=null,max=null;
        if (args.has("min")||args.has("max")) {
            if (!(args.has("min")&&args.has("max")) || args.has("pos")) throw new IllegalArgumentException("Expected min and max or pos");
            min=position(args.get("min"));max=position(args.get("max"));
            if (min.x()>max.x() || min.y()>max.y() || min.z()>max.z()) throw new IllegalArgumentException("Invalid region");
        } else if (args.has("pos")) min=max=position(args.get("pos"));
        if (min!=null && part.isEmpty() && index.blueprint().parts().size()>1)
            throw new IllegalArgumentException("Specify partId for a multi-part blueprint");
        return new Region(part,instance,name,min,max,frame);
    }
    private static void page(SourceIndex index,JsonObject args,JsonObject result,Region selected) {
        int offset=number(args,"offset",0),limit=number(args,"limit",Integer.MAX_VALUE);
        if (offset<0 || limit<1) throw new IllegalArgumentException("Invalid page");
        int count=0;
        var slice=new JsonArray();
        boolean include=selected.filtered() || args.has("offset") || args.has("limit");
        for (var c:index.blueprint().cells()) {
            if (!selected.accepts(index,c.part(),c.owner(),c.pos())) continue;
            if (count++>=offset && include && slice.size()<limit) slice.add(Json.GSON.toJsonTree(c));
        }
        result.addProperty("cells",count);
        if (!include) return;
        result.add("items",slice);
        result.addProperty("total",count);
        result.addProperty("offset",offset);
        if (offset+slice.size()<count) result.addProperty("next",offset+slice.size());
    }
    private static JsonObject query(SourceIndex index, JsonObject args, JsonObject result, String instance,Frame frame) throws IOException {
        var bp=index.blueprint();
        var selected=region(index,args,instance,frame);
        Blueprint.Port contact=args.has("port")?bp.port(required(args,"port")):null;
        if (contact!=null && !selected.accepts(index,contact.part(),contact.owner(),contact.pos()))
            throw new IllegalArgumentException("PORT_MISMATCH Contact outside selected region");
        result.addProperty("name",bp.name());
        result.add("parts",Json.GSON.toJsonTree(bp.parts().stream().filter(p->selected.part.isEmpty()||selected.part.equals(p.id())).toList()));
        var ports=bp.ports().stream().filter(p->selected.accepts(index,p.part(),p.owner(),p.pos())).toList();
        result.add("interfaces",Json.GSON.toJsonTree(ports));
        if (selected.filtered()) {
            var contacts=index.ports().stream().filter(p->selected.contact(index,p)).toList();
            result.add("contacts",Json.GSON.toJsonTree(contacts));
        }
        if (args.has("network")) result.add("network",Json.GSON.toJsonTree(index.network(selected.network)));
        else if (!index.names().isEmpty()) {
            var names=index.names().stream().filter(name->!selected.filtered() || index.network(name).stream().anyMatch(net->
                    net.has("points")&&net.getAsJsonArray("points").asList().stream().anyMatch(pos->
                        selected.accepts(index,required(net,"part"),"",Json.GSON.fromJson(pos,Pos.class))))).toList();
            result.add("networkNames",Json.GSON.toJsonTree(names));
        }
        if (bp.metadata().has("obligations")) result.add("obligations",bp.metadata().get("obligations"));
        page(index,args,result,selected);
        if (args.has("report")) {
            JsonObject report = Json.read(Path.of(required(args,"report")));
            requireSame(result,report,"candidateId","designId","profileId");
            for (String key:List.of("specId","runId","test","status","measurementOnly","ports","diagnostics",
                    "observedEdges","assertions","environment","assertionStatus","unverifiedRequirements","obligations"))
                if (report.has(key)) result.add(key,report.get(key));
            if (selected.filtered() && result.has("ports") && result.get("ports").isJsonObject()) {
                var filtered=new JsonObject();
                var verdicts=result.getAsJsonObject("ports");
                for (var p:ports) if (verdicts.has(p.name())) filtered.add(p.name(),verdicts.get(p.name()));
                result.add("ports",filtered);
            }
            if (!result.has("historicalOnly") && report.has("warnings")) result.add("warnings",report.get("warnings"));
            if (result.has("historicalOnly")) {
                if (result.has("status")) result.add("historicalStatus",result.remove("status"));
                result.addProperty("status","HISTORICAL");
            }
        } else {
            result.add("ports",result.get("interfaces"));
            result.addProperty("status","LOADED");
        }
        return result;
    }

    private static boolean belongs(String path, String parent) {
        return path!=null && (path.equals(parent) || path.startsWith(parent+"."));
    }

    private record Frame(String part, Transform transform, JsonObject source) {}

    private static Frame frame(Path file, SourceIndex index, String instance) throws IOException {
        var bp=index.blueprint();
        var exact=index.transform(instance);
        if (exact!=null && exact.has("worldTransform"))
            return new Frame(required(exact,"part"),Json.GSON.fromJson(exact.get("worldTransform"),Transform.class),exact.getAsJsonObject("source"));
        JsonArray placements = bp.metadata().getAsJsonArray("instancePlacements");
        if (placements==null) {
            Path adjacent = file.resolveSibling(file.getFileName()+".files");
            Path layout = (Files.isDirectory(adjacent) ? adjacent : file.toAbsolutePath().getParent())
                    .resolve("ir").resolve("layout.json");
            layout=IrFiles.stored(layout);
            if (!Files.isRegularFile(layout)) throw new IllegalArgumentException("No instance transforms for "+instance);
            JsonObject ir = IrFiles.read(layout);
            if (!bp.candidateId().equals(required(ir,"candidateId")))
                throw new IllegalArgumentException("TRACE_EVIDENCE_MISMATCH Mismatched candidateId in layout");
            placements = ir.getAsJsonArray("placements");
        }
        if (placements==null) throw new IllegalArgumentException("Missing placements in layout");
        // Installation records are emitted from children to parents. Order by path depth before composition.
        var chain = new TreeMap<String,JsonObject>(Comparator.comparingInt(String::length).thenComparing(String::compareTo));
        for (var element:placements) {
            JsonObject record = element.getAsJsonObject();
            if (!record.has("instance")) continue;
            String path = required(record,"instance");
            if (belongs(instance,path)) chain.put(path,record);
        }
        if (!chain.containsKey(instance)) throw new IllegalArgumentException("UNKNOWN_INSTANCE "+instance);
        String part = required(chain.get(instance),"part");
        Transform total = Transform.IDENTITY;
        for (var link : chain.entrySet()) {
            JsonObject record = link.getValue();
            if (!required(record,"part").equals(part)) throw new IllegalArgumentException("Cross-part placement "+instance);
            Transform transform = Json.GSON.fromJson(record.get("transform"),Transform.class);
            JsonObject layout = bp.metadata().getAsJsonObject("layout");
            if (!part.equals(Blueprint.MAIN) && bp.metadata().has("partLayouts"))
                layout = bp.metadata().getAsJsonObject("partLayouts").getAsJsonObject(part);
            if (layout!=null) {
                JsonObject solved = layout.getAsJsonObject("placements");
                // Current compilers write the complete solved matrix on each relative placement.
                // Only legacy layouts need a pose reconstructed from a yaw and an anchor.
                if (!layout.has("transforms") && solved!=null && solved.has(link.getKey())) {
                    JsonObject pose = solved.getAsJsonObject(link.getKey());
                    String forward = switch (pose.get("yaw").getAsInt()) {
                        case 0 -> "+Z";
                        case 90 -> "-X";
                        case 180 -> "-Z";
                        case 270 -> "+X";
                        default -> throw new IllegalArgumentException("Invalid solved rotation");
                    };
                    Pos anchor = Json.GSON.fromJson(record.get("anchor"),Pos.class);
                    JsonObject anchors = bp.metadata().getAsJsonObject("anchors");
                    if (anchors!=null && anchors.has(link.getKey()))
                        anchor = Json.GSON.fromJson(anchors.getAsJsonObject(link.getKey()).get("default"),Pos.class);
                    transform = Transform.placement(anchor,Json.GSON.fromJson(pose.get("at"),Pos.class),"+Y",forward,null);
                }
            }
            total = total.compose(transform);
        }
        return new Frame(part,total,chain.get(instance).getAsJsonObject("source"));
    }

    public static Pos position(JsonElement value) {
        if (value.isJsonObject()) {
            var p=value.getAsJsonObject();
            if (p.has("x") && p.has("y") && p.has("z"))
                return new Pos(integer(p.get("x")),integer(p.get("y")),integer(p.get("z")));
        }
        if (value.isJsonArray()) {
            JsonArray p = value.getAsJsonArray();
            if (p.size()==3) return new Pos(integer(p.get(0)),integer(p.get(1)),integer(p.get(2)));
        } else if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            String[] p = value.getAsString().split(",",-1);
            if (p.length==3) return new Pos(Integer.parseInt(p[0].strip()),Integer.parseInt(p[1].strip()),Integer.parseInt(p[2].strip()));
        }
        throw new IllegalArgumentException("Expected pos [x,y,z] or x,y,z");
    }

    private static int integer(JsonElement value) { return value.getAsBigDecimal().intValueExact(); }

    // Keep only the last read-only source index and observation. Recheck content when paging:
    // an imported archive can be replaced in place with the same size and modification time.
    private record FileState(Path path,Object key,long length,java.nio.file.attribute.FileTime modified) {
        static FileState of(Path file)throws IOException {
            var real=file.toRealPath();
            var attrs=Files.readAttributes(real,BasicFileAttributes.class);
            return new FileState(real,attrs.fileKey(),attrs.size(),attrs.lastModifiedTime());
        }
        long checksum()throws IOException {
            var crc=new CRC32C();
            var buffer=new byte[262144];
            try(var input=Files.newInputStream(path)) {
                for(int n;(n=input.read(buffer))!=-1;)crc.update(buffer,0,n);
            }
            return crc.getValue();
        }
    }
    private record Decoded<T>(FileState state,long checksum,T data) {
        boolean matches(FileState before,Path file)throws IOException {
            return state.equals(before) && checksum==before.checksum() && state.equals(FileState.of(file));
        }
    }
    private record Readings(JsonObject report,Decoded<JsonObject> original) {}
    private static volatile SoftReference<Readings> recent=new SoftReference<>(null);
    private static volatile SoftReference<Decoded<SourceIndex>> recentIndex=new SoftReference<>(null);

    private static SourceIndex traceIndex(Path file)throws IOException {
        var before=FileState.of(file);
        var cached=recentIndex.get();
        if(cached!=null && cached.matches(before,file))return cached.data;
        var index=new SourceIndex(BlueprintIO.read(file));
        var checksum=before.checksum();
        if(!before.equals(FileState.of(file)))throw new IOException("STALE_REFERENCE 读取期间蓝图已变化");
        recentIndex=new SoftReference<>(new Decoded<>(before,checksum,index));
        return index;
    }
    private static JsonObject observations(Path dir,JsonObject report)throws IOException {
        Path file=ObservationArchive.originalFile(dir);
        var before=FileState.of(file);
        boolean paired=file.endsWith(ObservationArchive.HISTORY) && Files.isRegularFile(dir.resolve(ObservationArchive.PLAIN));
        var cached=recent.get();
        if(!paired && cached!=null && report.equals(cached.report) && cached.original.matches(before,file))
            return cached.original.data;
        var raw=ObservationArchive.readOriginal(dir);
        long checksum=before.checksum();
        if(!before.equals(FileState.of(file)))throw new IOException("STALE_REFERENCE 读取期间原始观测已变化");
        if(!paired)recent=new SoftReference<>(new Readings(report,new Decoded<>(before,checksum,raw)));
        return raw;
    }

    private static Path reportPath(JsonObject args)throws IOException {
        Path path=Path.of(required(args,"report")).toAbsolutePath().normalize();
        if(!Files.exists(path))throw new IOException("MISSING_RUN "+path);
        Path folder=Files.isDirectory(path)?path:path.getParent();
        if(path.equals(folder)||path.endsWith("report.json")||path.endsWith(ObservationArchive.HISTORY))
            return ObservationArchive.resolveMember(folder).resolve("report.json");
        return path;
    }

    private record Evidence(JsonObject report,JsonObject raw) {
        static Evidence load(Path reportFile,SourceIndex index) throws IOException {
            var report=Json.read(reportFile);
            if (report.has("members") && report.has("groupRunId"))
                throw new IllegalArgumentException("AMBIGUOUS_RUN 请选择验收组内一个具体运行的报告 "+report.get("groupRunId"));
            var raw=observations(reportFile.getParent(),report);
            requireSame(report,raw,"candidateId","designId","profileId","specId","runId");
            if (report.has("planId") && raw.has("planId")) requireSame(report,raw,"planId");
            if (index!=null) {
                var bp=index.blueprint();
                requireSame(obj("candidateId",bp.candidateId(),"designId",bp.designId(),"profileId",bp.profileId()),
                        raw,"candidateId","designId","profileId");
            }
            return new Evidence(report,raw);
        }
        void identify(JsonObject result) {
            for (String key:List.of("runId","specId","planId","environment"))
                if (report.has(key)) result.add(key,report.get(key));
        }
        Selected select(SourceIndex index,JsonObject args) {
            int seq=number(args,"event",0);
            String trial=string(args,"trial","");
            Selected found=null;
            for (var element:raw.getAsJsonArray("trials")) {
                var run=element.getAsJsonObject();
                String id=required(run,"id");
                if (!trial.isEmpty()&&!id.equals(trial) || !run.has("events")) continue;
                for (var row:run.getAsJsonArray("events")) {
                    var event=row.getAsJsonObject();
                    if (!event.has("seq")||integer(event.get("seq"))!=seq) continue;
                    if (found!=null) throw new IllegalArgumentException("AMBIGUOUS_EVENT "+seq+", specify trial");
                    found=new Selected(id,event,index==null?null:new PowerTrace(index,raw,run));
                }
            }
            if (found==null) throw new IllegalArgumentException("MISSING_EVENT "+seq+" in selected trials");
            return found;
        }
    }
    private record Selected(String trial,JsonObject event,PowerTrace trace) {
        Blueprint.Cell cell() { return trace.at(event); }
        void attach(JsonObject result) {
            result.addProperty("trial",trial);
            result.add("event",event);
            result.addProperty("eventCoverage",trace.complete());
        }
    }
    private static void copyInto(JsonObject result,JsonObject detail) {
        detail.entrySet().forEach(e->result.add(e.getKey(),e.getValue()));
    }

    private static JsonObject locate(SourceIndex index, JsonObject args, JsonObject result, Frame frame, Blueprint.Port port) throws IOException {
        Blueprint bp=index.blueprint();
        if (args.has("state") && args.has("slot")) throw new IllegalArgumentException("Choose state or slot");
        if (args.has("event") && !args.has("report")) throw new IllegalArgumentException("Missing report for event");
        Evidence evidence=args.has("report")?Evidence.load(reportPath(args),index):null;
        if (evidence!=null) evidence.identify(result);
        Selected selected=args.has("event")?evidence.select(index,args):null;
        if (selected!=null) selected.attach(result);
        if (args.has("entity")) {
            var detail=index.entity(number(args,"entity",-1));
            if (selected!=null || port!=null || args.has("pos") || args.has("state") || args.has("slot") ||
                    args.has("network") || args.has("instance") || args.has("partId")&&!args.get("partId").equals(detail.get("partId")))
                throw new IllegalArgumentException("Conflicting entity and location");
            copyInto(result,detail);
            return result;
        }
        if (args.has("network")) {
            var network=index.network(required(args,"network"));
            result.add("network",Json.GSON.toJsonTree(network));
            if (selected==null && port==null && !args.has("pos")) {
                page(index,args,result,region(index,args,string(args,"instance",""),frame));
                if (network.size()==1 && network.getFirst().has("source")) {
                    var entry=network.getFirst();
                    result.add("source",entry.get("source"));
                    result.add("provenance",index.context(string(entry,"path",""),required(entry,"part"),null,entry.get("source")));
                }
                result.addProperty("sourceStatus",result.has("source")?"KNOWN":"UNKNOWN");
                return result;
            }
        }
        if (selected!=null && selected.cell()==null) {
            if (port!=null && !port.name().equals(string(selected.event,"port","")) &&
                    !selected.trace.upstreamEvents(port).contains(integer(selected.event.get("seq"))))
                throw new IllegalArgumentException("PORT_MISMATCH Event does not belong to selected port");
            copyInto(result,selected.trace.drive(selected.event));
            result.add("sources",obj());
            return result;
        }
        String partId = string(args,"partId",frame!=null ? frame.part :
                port!=null ? port.part() : selected!=null ? selected.cell().part() : bp.parts().size()==1 ? bp.parts().getFirst().id() : "");
        if (partId.isEmpty()) throw new IllegalArgumentException("Specify partId, instance or port for a multi-part blueprint");
        bp.part(partId);
        if (frame!=null && !frame.part.equals(partId) || port!=null && !port.part().equals(partId))
            throw new IllegalArgumentException("Instance or port belongs to another partition");
        result.addProperty("partId",partId);
        Pos at;
        if (args.has("pos")) {
            Pos local = position(args.get("pos"));
            at = frame==null ? local : frame.transform.at(local);
            if (port!=null && !port.pos().equals(at)) throw new IllegalArgumentException("Position does not match the selected port");
        } else if (selected!=null) {
            at=selected.cell().pos();
        } else if (port!=null) {
            at=port.pos();
        } else if (frame!=null) {
            result.add("sources",obj("placement",frame.source));
            result.addProperty("sourceStatus",frame.source==null?"UNKNOWN":"KNOWN");
            if (frame.source!=null) result.add("source",frame.source);
            result.add("provenance",index.context(required(args,"instance"),partId,null,frame.source));
            return result;
        } else throw new IllegalArgumentException("Specify pos, instance, port, network, entity or report event");
        if (selected!=null && (!partId.equals(selected.cell().part()) || !at.equals(selected.cell().pos())))
            throw new IllegalArgumentException("Position does not match selected event");
        if (args.has("network")&&!index.contains(required(args,"network"),partId,at))
            throw new IllegalArgumentException("Position is outside the selected network");
        result.add("machinePos",Json.GSON.toJsonTree(at));
        if (frame!=null) result.add("localPos",Json.GSON.toJsonTree(frame.transform.inverse().at(at)));
        var cell=index.cell(partId,at);
        if (cell==null && port!=null) {
            result.add("sources",obj());
            result.addProperty("sourceStatus","UNKNOWN");
            return result;
        }
        if (cell==null) throw new IllegalArgumentException("UNKNOWN_CELL "+partId+" "+at.key());
        if (frame!=null&&!belongs(cell.owner(),required(args,"instance")))
            throw new IllegalArgumentException("Cell belongs to another instance");
        result.add("cell",Json.GSON.toJsonTree(cell));
        result.add("sources",Json.GSON.toJsonTree(cell.sources()));
        String field=string(args,"state",selected!=null&&cell.block().equals("minecraft:repeater")?"delay":"block");
        copyInto(result,index.describe(cell,field,args.has("slot")?number(args,"slot",-1):null));
        if (selected!=null) {
            if (port!=null&&!port.pos().equals(at)&&!selected.trace.upstreamEvents(port).contains(integer(selected.event.get("seq"))))
                throw new IllegalArgumentException("PORT_MISMATCH Event does not belong to selected port");
            selected.trace.upstream(result,cell,selected.event);
        } else if (evidence==null) new PowerTrace(index).upstream(result,cell,null);
        else recorded(index,args,result,evidence,cell);
        return result;
    }

    private static int number(JsonObject args,String key,int fallback) {
        return args.has(key) ? integer(args.get(key)) : fallback;
    }

    private static void recorded(SourceIndex index,JsonObject args,JsonObject result,Evidence evidence,Blueprint.Cell cell) {
        String trial=string(args,"trial","");
        int from=number(args,"from",Integer.MIN_VALUE),to=number(args,"to",Integer.MAX_VALUE);
        int offset=number(args,"offset",0),limit=number(args,"limit",Integer.MAX_VALUE);
        if (from>to || offset<0 || limit<1) throw new IllegalArgumentException("INVALID_WINDOW Invalid event window or page");
        var matching=new JsonArray();
        var routes=new JsonArray();
        boolean selected=false;
        int total=0;
        for (var element:evidence.raw.getAsJsonArray("trials")) {
            var run=element.getAsJsonObject();
            var id=required(run,"id");
            if (!trial.isEmpty()&&!trial.equals(id)) continue;
            selected=true;
            var timeline=new PowerTrace(index,evidence.raw,run);
            if (timeline.world(cell)!=null) result.add("world",Json.GSON.toJsonTree(timeline.world(cell)));
            if (!run.has("events")) continue;
            for (var row:run.getAsJsonArray("events")) {
                var event=row.getAsJsonObject();
                int gt=integer(event.get("gt"));
                if (gt<from || gt>to || !cell.equals(timeline.at(event))) continue;
                if (total++<offset || matching.size()>=limit) continue;
                var entry=event.deepCopy();
                entry.addProperty("trial",id);
                matching.add(entry);
                if (!event.has("before")||!event.has("after")||
                        (integer(event.get("before"))==0)==(integer(event.get("after"))==0)) continue;
                var route=obj("trial",id,"probeEvent",event.get("seq"),"gt",gt,"phase",event.get("phase"));
                timeline.upstream(route,cell,event);
                routes.add(route);
            }
        }
        if (!selected) throw new IllegalArgumentException("UNKNOWN_TRIAL "+trial);
        result.addProperty("offset",offset);
        result.addProperty("total",total);
        if (offset+matching.size()<total) result.addProperty("next",offset+matching.size());
        result.add("events",matching);
        result.add("transitions",routes);
        if (routes.size()==1) copyInto(result,routes.get(0).getAsJsonObject());
        else result.addProperty("upstreamStatus",routes.isEmpty()?"UNKNOWN":"MULTIPLE_TRANSITIONS");
    }

    private record Boundary(String trial,int gt,String phase) {}
    private static Map<Boundary,JsonArray> spatial(JsonObject raw,SourceIndex index,Region region) {
        if (region==null || !region.filtered() || !raw.has("spatialSamples")) return Map.of();
        var reads=new HashMap<Boundary,JsonArray>();
        for (var item:raw.getAsJsonArray("spatialSamples")) {
            var row=item.getAsJsonObject();
            if (!region.contact(index,row)) continue;
            var key=new Boundary(required(row,"trial"),integer(row.get("gt")),required(row,"phase"));
            reads.computeIfAbsent(key,k->new JsonArray()).add(row);
        }
        return reads;
    }

    private static JsonObject trace(JsonObject args) throws IOException {
        Path reportFile=reportPath(args);
        Path candidate=args.has("blueprint")?Path.of(required(args,"blueprint")):BlueprintIO.forEvidence(reportFile.toAbsolutePath().getParent());
        SourceIndex index=Files.isRegularFile(candidate)?traceIndex(candidate):null;
        if (index==null && (args.has("blueprint") || args.has("network") || args.has("pos") ||
                args.has("partId") || args.has("min") || args.has("max") || args.has("instance")))
            throw new IllegalArgumentException("MISSING_BLUEPRINT Missing blueprint for trace "+candidate);
        var evidence=Evidence.load(reportFile,index);
        JsonObject report=evidence.report,raw=evidence.raw;
        String instance=string(args,"instance","");
        Frame frame=instance.isBlank()?null:frame(candidate,index,instance);
        var region=index==null?null:region(index,args,instance,frame);
        if(args.has("view") || args.has("cursor") || args.has("out") || args.has("instance") || args.has("phase"))
            return new TraceViews(reportFile,report,raw,args,index,region!=null && region.filtered(),
                    cell->region==null || region.accepts(index,cell.part(),cell.owner(),cell.pos())).read();
        var reads=spatial(raw,index,region);
        var one=args.has("event")?evidence.select(index,args):null;
        int from = number(args,"from",Integer.MIN_VALUE), to = number(args,"to",Integer.MAX_VALUE);
        int offset = number(args,"offset",0), limit = number(args,"limit",Integer.MAX_VALUE);
        if (from>to || offset<0 || limit<1) throw new IllegalArgumentException("INVALID_WINDOW Invalid trace window or page");
        String port = string(args,"port",""), trial = string(args,"trial","");
        var portDefs = raw.getAsJsonObject("ports");
        if (!port.isEmpty() && (portDefs==null || !portDefs.has(port))) throw new IllegalArgumentException("UNKNOWN_PORT "+port);
        var contacts=new HashSet<String>();
        if (region!=null && region.filtered()) {
            for (var p:index.blueprint().ports()) if (region.accepts(index,p.part(),p.owner(),p.pos())) contacts.add(p.name());
            if (!port.isEmpty()&&!contacts.contains(port)) throw new IllegalArgumentException("Port outside the selected region");
        }
        var samples = new JsonArray();
        var events = new JsonArray();
        int total = 0;
        boolean selected = false;
        for (var element : raw.getAsJsonArray("trials")) {
            JsonObject run = element.getAsJsonObject();
            String id = required(run,"id");
            if (!trial.isEmpty() && !trial.equals(id) || one!=null && !one.trial.equals(id)) continue;
            selected = true;
            var timeline=index==null?null:one!=null?one.trace:new PowerTrace(index,raw,run);
            var related=timeline==null || port.isEmpty()?Set.<Integer>of():timeline.upstreamEvents(index.blueprint().port(port));
            var windows = new ArrayList<long[]>();
            for (var row : run.getAsJsonArray("samples")) {
                JsonObject sample = row.getAsJsonObject();
                int gt = integer(sample.get("gt"));
                if (gt<from || gt>to) continue;
                if (one!=null && (gt!=integer(one.event.get("gt")) ||
                        !required(sample,"phase").equals(TrialArchive.samplePhase(one.event,"tick")))) continue;
                if (total++<offset || samples.size()>=limit) continue;
                String phase = required(sample,"phase");
                JsonObject item = obj("trial",id,"gt",gt,"phase",phase);
                JsonObject values = sample.getAsJsonObject("values");
                if (port.isEmpty() && region!=null && region.filtered()) {
                    var filtered=new JsonObject();
                    values.entrySet().forEach(e->{if (contacts.contains(e.getKey())) filtered.add(e.getKey(),e.getValue());});
                    item.add("values",filtered);
                } else if (port.isEmpty()) item.add("values",values);
                else {
                    if (!values.has(port)) throw new IllegalArgumentException("Missing "+port+" at "+gt+" "+phase);
                    item.addProperty("port",port);
                    item.add("value",values.get(port));
                }
                var spatial=reads.get(new Boundary(id,gt,phase));
                if (spatial!=null) item.add("spatial",spatial);
                samples.add(item);
                long tick = 2L*gt+(phase.equals("post") ? 1 : 0);
                if (windows.isEmpty() || windows.getLast()[1]+1!=tick) windows.add(new long[]{tick,tick});
                else windows.getLast()[1] = tick;
            }
            if (run.has("events")) for (var row : run.getAsJsonArray("events")) {
                JsonObject event = row.getAsJsonObject();
                if (one!=null && one.event!=event) continue;
                int gt = integer(event.get("gt"));
                long tick = 2L*gt+(TrialArchive.samplePhase(event,"tick").equals("post") ? 1 : 0);
                if (one==null) {
                    if (windows.stream().noneMatch(w -> tick>=w[0] && tick<=w[1])) continue;
                } else if (gt<from || gt>to || offset>0) continue;
                if (!port.isEmpty() && !relevant(timeline==null?report:null,id,event,port,portDefs.getAsJsonObject(port))
                        && !(event.has("seq")&&related.contains(integer(event.get("seq"))))) continue;
                var cell=timeline==null?null:timeline.at(event);
                if (region!=null && region.filtered() && (cell==null || !region.accepts(index,cell.part(),cell.owner(),cell.pos()))) continue;
                JsonObject item = event.deepCopy();
                item.addProperty("trial",id);
                if (cell!=null) {
                    item.addProperty("partId",cell.part());
                    item.add("machinePos",Json.GSON.toJsonTree(cell.pos()));
                    item.addProperty("owner",cell.owner());
                    if (one!=null || args.has("blueprint") || region.filtered() || !port.isEmpty()) {
                        var detail=index.describe(cell,cell.block().equals("minecraft:repeater")?"delay":"block",null);
                        timeline.upstream(detail,cell,event);
                        item.add("location",detail);
                    }
                } else if (timeline!=null) {
                    item.add("location",timeline.drive(event));
                }
                events.add(item);
            }
        }
        if (!selected) throw new IllegalArgumentException("UNKNOWN_TRIAL "+trial);
        String identity=report.has("fixtureId")?"fixtureId":"candidateId";
        var result = obj(identity,report.get(identity),"runId",report.get("runId"),
                "specId",report.get("specId"),"samples",samples,"events",events,"offset",offset,"total",total);
        for (var key:List.of("designId","profileId","planId")) if (report.has(key)) result.add(key,report.get(key));
        if (offset+samples.size()<total) result.addProperty("next",offset+samples.size());
        return result;
    }

    private static boolean relevant(JsonObject report, String trial, JsonObject event, String port, JsonObject def) {
        if (port.equals(string(event,"port","")) || def!=null && event.has("world") && event.get("world").equals(def.get("world")))
            return true;
        if (!event.has("seq") || report==null || !report.has("diagnostics")) return false;
        for (var row:report.getAsJsonArray("diagnostics")) {
            JsonObject diagnostic = row.getAsJsonObject();
            if (!port.equals(string(diagnostic,"port","")) || !trial.equals(string(diagnostic,"trial",""))) continue;
            if (event.get("seq").equals(diagnostic.get("event"))) return true;
            if (diagnostic.has("upstreamPath")) for (var hop:diagnostic.getAsJsonArray("upstreamPath"))
                if (event.get("seq").equals(hop.getAsJsonObject().get("seq"))) return true;
        }
        return false;
    }
}
