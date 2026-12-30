package dev.rsl.bridge;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.history.RunTimeline;
import dev.rsl.history.RunTimeline.Point;
import dev.rsl.sim.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Predicate;
import static dev.rsl.history.RunTimeline.*;
import static dev.rsl.core.Json.obj;

/** Paged views over one archived candidate. All coordinates, source decisions
 * and events come from the supplied run, including when exporting a local viewer. */
final class TraceViews {
    private final SourceIndex index;
    private final PowerTrace trace;
    private final JsonObject report,raw,trial,args;
    private final RunTimeline timeline;
    private final Path directory;
    private final Set<String> channels=new LinkedHashSet<>();
    private final Set<Integer> relevant;
    private final Predicate<Blueprint.Cell> region;
    private final boolean filter;
    private final String port;
    private final Map<Blueprint.Cell,List<String>> pins=new HashMap<>();

    TraceViews(Path file,JsonObject report,JsonObject raw,JsonObject args,SourceIndex index,
               boolean filter,Predicate<Blueprint.Cell> region) {
        this.report=report;this.raw=raw;this.args=args;this.index=index;
        this.directory=file.toAbsolutePath().getParent();
        trial=RunTimeline.choose(report,raw,args);
        timeline=new RunTimeline(report,trial,args);
        this.filter=filter;this.region=region;
        trace=index==null?null:new PowerTrace(index,raw,trial);
        port=text(args,"port");
        var related=new HashSet<Integer>();
        if(index!=null)for(var contact:index.blueprint().ports()) {
            var cell=index.cell(contact.part(),contact.pos());
            if(cell!=null)pins.computeIfAbsent(cell,k->new ArrayList<>()).add(contact.name());
            if(!port.isEmpty() && !contact.name().equals(port) && !contact.name().startsWith(port+"["))continue;
            if(filter && (cell==null || !region.test(cell)))continue;
            channels.add(contact.name());
            if(!port.isEmpty())related.addAll(trace.upstreamEvents(contact));
        }
        if(index==null && raw.has("ports"))
            for(String name:raw.getAsJsonObject("ports").keySet())if(port.isBlank()||port.equals(name))channels.add(name);
        if(!port.isBlank() && channels.isEmpty())throw new IllegalArgumentException("UNKNOWN_PORT "+port);
        relevant=Set.copyOf(related);
    }

    private JsonObject sample(Point point) {
        var row=obj("trial",timeline.trial(),"stage",point.stage(),"gt",point.gt(),"phase",point.phase());
        var levels=point.data().getAsJsonObject(point.event()?"afterValues":"values");
        var selected=new JsonObject();
        if(levels!=null)for(var entry:levels.entrySet()) {
            if((filter||!port.isBlank()) && !channels.contains(entry.getKey()))continue;
            selected.add(entry.getKey(),entry.getValue());
        }
        if(!point.event() || levels!=null)row.add("values",selected);
        if(point.event())row.addProperty("seq",point.sequence());
        if(!port.isEmpty() && selected.has(port)) {
            row.addProperty("port",port);
            row.add("value",selected.get(port));
        }
        return row;
    }
    private boolean includeEvent(Point point) {
        if(!point.event())return false;
        if(args.has("event") && point.sequence()!=number(args,"event",0))return false;
        if(!port.isEmpty() && !channels.contains(text(point.data(),"port")) && !relevant.contains(point.sequence()))return false;
        var cell=trace==null?null:trace.at(point.data());
        return !filter || cell!=null && region.test(cell);
    }
    private JsonObject event(Point point,boolean detail) {
        var row=new JsonObject();
        for(var pair:point.data().entrySet())
            if(detail || !Set.of("afterValues","beforeValues").contains(pair.getKey()))
                row.add(pair.getKey(),pair.getValue());
        if(!detail && point.data().has("afterValues")) {
            var values=point.data().getAsJsonObject("afterValues");
            var subset=new JsonObject();
            for(String pin:channels)if(values.has(pin))subset.add(pin,values.get(pin));
            row.add("afterValues",subset);
        }
        row.addProperty("trial",timeline.trial());
        row.addProperty("stage",point.stage());
        if(trace==null)return row;
        var cell=trace.at(point.data());
        if(cell!=null) {
            row.addProperty("owner",cell.owner());row.addProperty("partId",cell.part());
            row.add("machinePos",Json.GSON.toJsonTree(cell.pos()));
            if(detail) {
                var location=index.describe(cell,cell.block().equals("minecraft:repeater")?"delay":"block",null);
                trace.upstream(location,cell,point.data());row.add("location",location);
            }
        } else if(detail)row.add("location",trace.drive(point.data()));
        return row;
    }
    private boolean includeSample(Point p) {
        if(p.event()||!timeline.includes(p))return false;
        var focus=timeline.focus();
        return !args.has("event")||focus!=null&&p.boundary()==focus.boundary()&&p.stage().equals(focus.stage());
    }
    private JsonArray samples() {
        var result=new JsonArray();
        for(var p:timeline.points())if(includeSample(p)) {
            // Preserve the page count without copying a full pin map for every off-page tick.
            int i=result.size();
            result.add(i<timeline.offset || i>=(long)timeline.offset+timeline.limit?JsonNull.INSTANCE:sample(p));
        }
        return result;
    }
    private JsonArray events(boolean detail) {
        var result=new JsonArray();
        int count=0;
        for(var p:timeline.points())if(timeline.includes(p)&&includeEvent(p)) {
            if(detail && (count<timeline.offset || count>=(long)timeline.offset+timeline.limit))result.add(JsonNull.INSTANCE);
            else result.add(event(p,detail));
            count++;
        }
        return result;
    }

    private static final class Stats {
        int min=Integer.MAX_VALUE,max=Integer.MIN_VALUE,high,present,rises,falls;
        Integer prior;
        String stage="";
        long last=Long.MIN_VALUE;
        final JsonArray spans=new JsonArray();
        JsonObject active;
        void observe(JsonElement part,int gt,String phase,String which,int stride,boolean waveform) {
            long time=2L*gt+(phase.equals("post")?1:0);
            if(part==null || part.isJsonNull()) {prior=null;return;}
            int value=part.getAsInt();
            boolean contiguous=which.equals(stage) && time==last+stride && prior!=null;
            var mark=waveform?obj("gt",gt,"phase",phase):null;
            if(!contiguous || prior!=value) {
                if(waveform) {
                    active=obj("stage",which,"from",mark,"value",value);
                    spans.add(active);
                }
                if(contiguous && prior==0 && value!=0)rises++;
                if(contiguous && prior!=0 && value==0)falls++;
            }
            if(waveform)active.add("to",mark);
            min=Math.min(min,value);max=Math.max(max,value);
            if(value!=0)high++;
            present++;prior=value;last=time;stage=which;
        }
        JsonObject report(String pin,int expected) {
            var row=obj("port",pin,"samples",present,"missing",expected-present,"highSamples",high,
                    "observedRises",rises,"observedFalls",falls);
            if(present>0) {row.addProperty("min",min);row.addProperty("max",max);}
            return row;
        }
    }
    private JsonArray waveforms(JsonArray samples) {
        var result=new JsonArray();
        int stride=timeline.phase.isBlank()?1:2;
        for(String channel:channels) {
            var stat=new Stats();
            for(var item:samples) {
                var row=item.getAsJsonObject();
                stat.observe(row.getAsJsonObject("values").get(channel),number(row,"gt",0),
                        text(row,"phase"),text(row,"stage"),stride,true);
            }
            var pin=stat.report(channel,samples.size());
            pin.add("segments",stat.spans);
            result.add(pin);
        }
        return result;
    }
    /** A stats page counts every selected boundary, but only for the requested channels. */
    private JsonArray stats() {
        int stride=timeline.phase.isBlank()?1:2;
        var result=new JsonArray();
        for(String channel:channels) {
            int i=result.size();
            if(i<timeline.offset || i>=(long)timeline.offset+timeline.limit) {
                result.add(JsonNull.INSTANCE);
                continue;
            }
            var stat=new Stats();
            int count=0;
            for(var p:timeline.points())if(includeSample(p)) {
                var values=p.data().getAsJsonObject("values");
                stat.observe(values==null?null:values.get(channel),p.gt(),p.phase(),p.stage(),stride,false);
                count++;
            }
            result.add(stat.report(channel,count));
        }
        return result;
    }
    private JsonArray instances() {
        if(index==null)throw new IllegalArgumentException("MISSING_BLUEPRINT 需要记录对应的蓝图");
        var result=new JsonArray();
        String selected=text(args,"instance");
        var byName=new LinkedHashMap<String,JsonObject>();
        for(var e:rows(index.blueprint().metadata().getAsJsonObject("traceData"),"instances")) {
            var frame=e.getAsJsonObject();
            String path=text(frame,"path");
            if(!selected.isEmpty()&&!path.equals(selected)&&!path.startsWith(selected+"."))continue;
            var row=frame.deepCopy();
            if(!path.isEmpty())row.addProperty("parent",path.contains(".")?path.substring(0,path.lastIndexOf('.')):"");
            if(index.transform(path)!=null)row.add("placement",index.transform(path));
            byName.put(path,row);
        }
        var counts=new HashMap<String,Integer>();
        for(var cell:index.blueprint().cells())if(region.test(cell)) {
            String owner=cell.owner();
            while(!byName.containsKey(owner) && !owner.isEmpty())
                owner=owner.lastIndexOf('.')<0?"":owner.substring(0,owner.lastIndexOf('.'));
            counts.merge(owner,1,Integer::sum);
        }
        byName.forEach((name,row)->{
            row.addProperty("ownCells",counts.getOrDefault(name,0));
            result.add(row);
        });
        return result;
    }
    private JsonArray scene(boolean exporting) {
        if(index==null)throw new IllegalArgumentException("MISSING_BLUEPRINT 需要记录对应的蓝图");
        var cells=new JsonArray();
        var placed=new LinkedHashMap<Blueprint.Cell,JsonObject>();
        int count=0;
        for(var cell:index.blueprint().cells()) {
            if(!cell.material() || !region.test(cell))continue;
            if(!exporting && (count<timeline.offset || count>=(long)timeline.offset+timeline.limit)) {
                cells.add(JsonNull.INSTANCE);count++;continue;
            }
            var row=obj("block",cell.block(),"state",cell.state(),"partId",cell.part(),"owner",cell.owner(),
                    "dimension",trace.dimension(cell),"machinePos",cell.pos());
            if(trace.world(cell)!=null)row.add("world",Json.GSON.toJsonTree(trace.world(cell)));
            if(pins.containsKey(cell))row.add("ports",Json.GSON.toJsonTree(pins.get(cell)));
            boolean delay=cell.block().equals("minecraft:repeater");
            var source=cell.sources().get(delay?"delay":"block");
            if(source!=null)row.add("source",Json.GSON.toJsonTree(source));
            row.addProperty("sourceStatus",source==null?"UNKNOWN":"KNOWN");
            if(delay) {
                var detail=index.describe(cell,"delay",null);
                row.add("delay",detail.get("effectiveValue"));
                var context=detail.getAsJsonObject("provenance");
                if(context.has("automaticDecision"))row.add("automaticDecision",context.get("automaticDecision"));
                if(!exporting)row.add("location",detail);
            }
            cells.add(row);placed.put(cell,row);count++;
        }
        var state=new HashMap<Blueprint.Cell,JsonElement>();
        var touched=new HashSet<Blueprint.Cell>();
        var cursor=timeline.focus();
        var data=cursor==null?null:sample(cursor).getAsJsonObject("values");
        boolean before=true;
        if(trace.complete())for(var point:timeline.points()) {
            if(point.event()) {
                var cell=trace.at(point.data());
                var row=placed.get(cell);
                if(row!=null && point.data().has("before") && point.data().has("after") &&
                        Set.of("power","powered","repeater","signal").contains(text(point.data(),"kind"))) {
                    if(touched.add(cell)) {
                        state.put(cell,point.data().get("before"));
                        if(exporting)row.add("initialPower",point.data().get("before"));
                    }
                    if(before)state.put(cell,point.data().get("after"));
                }
            }
            if(cursor==point)before=false;
        }
        for(var entry:placed.entrySet()) {
            var cell=entry.getKey();var row=entry.getValue();
            if(cursor!=null && state.containsKey(cell)) {
                row.add("power",state.get(cell));row.addProperty("powerBasis","event");
            }
            if(data!=null && pins.containsKey(cell))for(String pin:pins.get(cell)) {
                if(!data.has(pin))continue;
                row.add("power",data.get(pin));row.addProperty("powerBasis",cursor.event()?"afterValues":"sample");
                break;
            }
        }
        return cells;
    }
    private JsonArray stops() throws IOException {
        var file=directory.resolve("breakpoints.json");
        var result=new JsonArray();
        if(!Files.isRegularFile(file))return result;
        var history=Json.read(file);
        if(!text(report,"runId").equals(text(history,"runId")))throw new IllegalArgumentException("TRACE_EVIDENCE_MISMATCH breakpoints");
        for(var item:rows(history,"actions")) {
            var row=item.getAsJsonObject();
            int gt=number(row,"gt",0);
            if(timeline.trial().equals(text(row,"trial")) && gt>=timeline.from && gt<=timeline.to)result.add(row);
        }
        return result;
    }
    private JsonArray findings(String key) {
        var items=new JsonArray();
        for(var item:rows(report,key)) {
            var row=item.getAsJsonObject();
            if(row.has("trial")&&!text(row,"trial").equals(timeline.trial()))continue;
            if(!port.isEmpty() && row.has("port") && !channels.contains(text(row,"port")))continue;
            items.add(item);
        }
        return items;
    }
    private JsonObject summary() {
        var brief=new JsonObject();
        for(String k:List.of("test","status","measurementOnly","assertionStatus","assertions","semanticRevision","runs"))
            if(report.has(k))brief.add(k,report.get(k));
        var all=new JsonArray();
        for(var trial:rows(raw,"trials")) {
            var row=trial.getAsJsonObject();
            all.add(obj("trial",row.get("id"),"samples",rows(row,"samples").size(),"events",rows(row,"events").size()));
        }
        brief.add("trials",all);
        brief.add("diagnostics",findings("diagnostics"));
        brief.add("metrics",findings("metrics"));
        brief.add("uncovered",findings("uncovered"));
        brief.add("unexecuted",findings("unexecuted"));
        return brief;
    }
    JsonObject read() throws IOException {
        String name=text(args,"view");
        if(name.isBlank())name=args.has("out")?"scene":args.has("event")?"events":"waveform";
        var answer=timeline.envelope(name,p->!p.event()||includeEvent(p));
        var focus=timeline.focus();
        if(focus!=null) {
            answer.add("sample",sample(focus));
            if(focus.event())answer.add("event",event(focus,true));
        }
        if(trace!=null)answer.addProperty("eventCoverage",trace.complete());
        switch(name) {
            case "summary" -> answer.add("summary",summary());
            case "waveform" -> {
                var samples=samples();
                timeline.page(answer,"samples",samples);
                answer.add("waveforms",waveforms(answer.getAsJsonArray("samples")));
                var visible=new HashSet<String>();
                for(var e:answer.getAsJsonArray("samples")) {
                    var s=e.getAsJsonObject();
                    visible.add(text(s,"stage")+"/"+s.get("gt")+"/"+text(s,"phase"));
                }
                var events=new JsonArray();
                for(var p:timeline.points())
                    if(includeEvent(p) && visible.contains(p.stage()+"/"+p.gt()+"/"+p.samplePhase()))events.add(event(p,false));
                answer.add("events",events);
            }
            case "events" -> timeline.page(answer,"events",events(true));
            case "stats" -> {
                timeline.page(answer,"stats",stats());
                answer.add("metrics",findings("metrics"));
                answer.add("protocols",findings("protocols"));
            }
            case "scene" -> {
                if(!args.has("out") || args.has("limit") || args.has("offset"))
                    timeline.page(answer,"cells",scene(false));
            }
            case "instances" -> timeline.page(answer,"instances",instances());
            case "breakpoints" -> timeline.page(answer,"breakpoints",stops());
            default -> throw new IllegalArgumentException("UNKNOWN_TRACE_VIEW "+name);
        }
        if(args.has("out"))export(answer);
        return answer;
    }
    private void export(JsonObject result) throws IOException {
        var models=scene(true);
        var data=timeline.envelope("scene",p->!p.event()||includeEvent(p));
        var frames=new JsonArray();
        for(var p:timeline.points()) {
            if(p.event()) {
                var cell=trace.at(p.data());
                if(!includeEvent(p) && (cell==null || !region.test(cell)))continue;
                var row=event(p,false);
                row.addProperty("visible",timeline.includes(p)&&includeEvent(p));
                frames.add(row);
            } else if(timeline.includes(p))frames.add(sample(p));
        }
        data.add("cells",models);data.add("frames",frames);data.add("instances",instances());
        data.add("summary",summary());data.add("breakpoints",stops());
        data.addProperty("eventCoverage",trace.complete());
        data.addProperty("sampleStep",timeline.phase.isBlank()?1:2);
        data.add("ports",Json.GSON.toJsonTree(channels));
        String page;
        try(var source=TraceViews.class.getResourceAsStream("trace.html")) {
            if(source==null)throw new IOException("MISSING_TRACE_VIEW trace.html");
            page=new String(source.readAllBytes(),StandardCharsets.UTF_8);
        }
        var file=Path.of(text(args,"out")).toAbsolutePath();
        Files.createDirectories(file.getParent());
        String safe=data.toString().replace("<","\\u003c").replace(">","\\u003e").replace("&","\\u0026");
        Files.writeString(file,page.replace("%%TRACE_DATA%%",safe),StandardCharsets.UTF_8,StandardOpenOption.CREATE_NEW);
        result.addProperty("out",file.toString());result.addProperty("cellCount",models.size());
    }
}
