package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.sim.JudgmentFacts.*;
import static dev.rsl.sim.TimingTrace.*;

/** Translate recorded reads into facts and frozen machine addresses. Context
 * around an observed state is a separate fact, never another assertion read. */
final class ReadFacts {
    private final Blueprint bp;
    private final Scenario spec;
    private final JudgmentFacts.Samples samples;
    private record ActionRead(Scenario.Action action,int index,JsonObject replay,ReadTrace trace) {}
    private final Map<String,Map<Integer,ActionRead>> captures=new HashMap<>();
    private Installation placement;
    private SourceIndex index;
    ReadFacts(Blueprint bp,Scenario spec,JudgmentFacts.Samples samples) {
        this.bp=bp;this.spec=spec;this.samples=samples;
    }
    void action(String trial,int slot,Scenario.Action action,int index,JsonObject replay,ReadTrace trace) {
        captures.computeIfAbsent(trial,k->new HashMap<>()).put(slot,new ActionRead(action,index,replay,trace));
    }
    private void actionReads(JsonObject item,JsonObject row,Set<JsonObject> objects) {
        var captured=captures.getOrDefault(text(item,"trial"),Map.of()).get(number(row,"slot"));
        if(captured==null) {
            gap(item,"ACTION_NOT_EXECUTED","此分支没有执行取值动作 "+number(row,"slot"));
            return;
        }
        var action=captured.action;
        row.addProperty("evaluationIndex",captured.index);
        row.addProperty("capturedGt",action.gt());
        if(action.source()!=null) {
            row.add("captureSource",Json.GSON.toJsonTree(action.source()));
            row.addProperty("capturedStage","setup".equals(action.source().reason())?"setup":"timeline");
        }
        row.add("capturedPhase",captured.replay.get("phase"));
        copy(row,captured.replay,"uses","reads","status","history");
        var values=new JsonArray();
        for(var input:captured.trace.reads) {
            var subject=subject(input,item);
            if(!subject.isEmpty())objects.add(subject);
            var evidence=subject.deepCopy();
            copy(evidence,input.query(),"op","range","predicate","from","to");
            if(input.value()!=null)evidence.add("value",ComparisonFacts.value(input.value()));
            if(input.missing()!=null)evidence.addProperty("message",input.missing());
            values.add(evidence);
        }
        if(!values.isEmpty())row.add("capturedReads",values);
    }
    void describe(JsonObject item,ReadTrace trace,JsonObject expression) {
        var reads=item.getAsJsonArray("readSet");
        var facts=item.getAsJsonArray("facts");
        var objects=new LinkedHashSet<JsonObject>();
        String stage=text(item,"stage");
        int evaluated=number(item.getAsJsonObject("time"),"evaluatedGt",number(item,"gt",0));
        var intervals=new HashSet<JsonObject>();
        if(trace.value!=null && !item.has("value"))item.add("value",ComparisonFacts.value(trace.value));
        for(var read:trace.reads) {
            var request=read.query();
            String op=text(request,"op");
            var row=obj("op",op,"stage",stage,"gt",read.gt(),"phase",read.phase());
            if(read.fromGt()!=read.gt()) {
                row.addProperty("fromGt",read.fromGt());row.addProperty("fromPhase",read.phase());
                row.addProperty("toGt",read.gt());row.addProperty("toPhase",read.phase());
                row.addProperty("readCount",1L+read.gt()-read.fromGt());
            }
            var subject=subject(read,item);
            subject.entrySet().forEach(e->row.add(e.getKey(),e.getValue()));
            if("slot".equals(op))actionReads(item,row,objects);
            else if(!subject.isEmpty())objects.add(subject);
            copy(row,request,"range","from","to","step","expected","predicate","events","event","signal");
            if(request.has("phase"))row.add("requestedPhase",request.get("phase"));
            signalReads(row,read.inputs(),item);
            if(read.value()!=null) {
                row.add("value",ComparisonFacts.value(read.value()));
                row.addProperty("valueType",ComparisonFacts.type(read.value()));
            }
            if(read.missing()!=null) {
                row.addProperty("outcome",read.missing().equals("NoEvent")?"NO_EVENT":"MISSING");
                row.addProperty("message",read.missing());
            }
            int ordinal=reads.size();
            reads.add(row);
            if(read.gt()!=evaluated)continue;
            var fact=obj("kind","READ","readIndex",ordinal,"basis","readSet/"+ordinal);
            copy(fact,row,"op","stage","gt","phase","part","port","item","entity","property","slot","value","outcome");
            if("quantity".equals(op) && row.has("value")) {
                fact.add("count",row.get("value"));
                fact.addProperty("unit","item");
                fact.addProperty("formula","sum(matching inventory counts)");
            }
            facts.add(fact);
            if("stateAt".equals(op) && read.value()!=null && "timeline".equals(stage)
                    && read.inputs().probes.size()==1 && intervals.add(subject))
                stateInterval(item,read,ordinal);
        }
        if(objects.size()==1)item.add("object",objects.getFirst());
        else if(objects.size()>1)item.add("object",obj("objects",objects));
        if(!trace.comparisons.isEmpty()) {
            var comparisons=new JsonArray();
            for(var c:trace.comparisons)comparisons.add(ComparisonFacts.describe(c));
            if(comparisons.size()>1)item.add("comparisons",comparisons);
            item.add("comparison",comparisons.get(comparisons.size()-1));
        }
        if(!trace.branches.isEmpty()) {
            var branches=new JsonArray();
            for(var b:trace.branches) {
                var branch=obj("gt",b.gt(),"op",text(b.expression(),"op"),"selected",b.selected());
                if(b.skipped()!=null)branch.add("skipped",obj("branch",b.skipped(),"status","UNEXECUTED"));
                branches.add(branch);
            }
            item.add("branches",branches);
        }
        item.addProperty("operator",text(expression,"op"));
        if(item.has("edge") && item.get("edge").isJsonObject()) {
            var edge=item.getAsJsonObject("edge");
            var fact=obj("kind","EDGE","basis","report.json#/checks/"+number(item,"reportCheckIndex",-1)+"/edge");
            if(edge.has("kind"))fact.add("edgeKind",edge.get("kind"));
            copy(fact,edge,"port","outcome","gt","phase","requestedPhase","expected","prerequisite",
                    "earliestGt","latestGt","independentProof","contacts");
            facts.add(fact);
        }
    }

    private static JsonArray xyz(Pos pos) {
        var array=new JsonArray();array.add(pos.x());array.add(pos.y());array.add(pos.z());return array;
    }
    void location(JsonObject target,String part,Pos local,String field,JsonObject sample,JsonObject item) {
        if(placement==null)placement=Installation.of(bp,spec);
        if(index==null)index=new SourceIndex(bp);
        String dimension=placement.dimension(part);
        Pos world=placement.world(part,local);
        target.addProperty("part",part);
        target.addProperty("dimension",dimension);
        for(String list:List.of("local","world","definitions"))if(!target.has(list))target.add(list,new JsonArray());
        target.getAsJsonArray("local").add(xyz(local));
        target.getAsJsonArray("world").add(xyz(world));
        var cell=index.cell(part,local);
        var definition=obj("part",part,"local",xyz(local));
        if(cell!=null) {
            definition.addProperty("owner",cell.owner());
            if(cell.origin()!=null)definition.add("blockSource",Json.GSON.toJsonTree(cell.origin()));
            if(!field.isBlank() && cell.sources().containsKey(field))
                definition.add("propertySource",Json.GSON.toJsonTree(cell.sources().get(field)));
        }
        if(!definition.has("blockSource"))definition.addProperty("sourceStatus","UNKNOWN");
        target.getAsJsonArray("definitions").add(definition);
        if(sample!=null && (sample.has("world") && !Json.GSON.toJsonTree(world).equals(sample.get("world"))
                || sample.has("dimension") && !dimension.equals(text(sample,"dimension"))))
            gap(item,"LOCATION_CONTRADICTION","采样位置与冻结部署不一致 "+part+"@"+local.key());
    }
    private JsonObject subject(ReadTrace.Read read,JsonObject item) {
        var request=read.query();
        var subject=new JsonObject();
        copy(subject,request,"part","port","lanes","property","item","entity","components","slot");
        String field=text(request,"property");
        for(var probe:read.inputs().probes) {
            var row=probe.sample();
            location(subject,probe.part(),probe.pos(),field,row,item);
            if(row==null)gap(item,"UNSAMPLED","未采样 "+probe.part()+"@"+probe.pos().key());
            else if(row.has("loaded") && !row.get("loaded").getAsBoolean() && !"loaded".equals(text(request,"op")))
                gap(item,"UNLOADED","采样区块未加载 "+probe.part()+"@"+probe.pos().key());
            else if(!field.isBlank() && (!row.has("state") || !row.getAsJsonObject("state").has(field)))
                gap(item,"PROPERTY_MISSING","方块 "+text(row,"block")+" 无属性读数 "+field);
        }
        var ports=new LinkedHashSet<>(read.inputs().samples.keySet());
        if(ports.isEmpty() && request.has("port"))ports.add(text(request,"port"));
        if(request.has("event"))ports.add(text(request.getAsJsonObject("event"),"port"));
        if(request.has("signal"))ports.add(text(request.getAsJsonObject("signal"),"port"));
        for(var event:rows(request,"events"))ports.add(text(event.getAsJsonObject(),"port"));
        var contacts=new JsonArray();
        for(String name:ports)for(var port:bp.ports())if(port.name().equals(name)) {
            var contact=obj("port",name,"type",port.type(),"owner",port.owner());
            location(contact,port.part(),port.pos(),"",null,item);
            contacts.add(contact);
        }
        if(contacts.size()==1)copy(subject,contacts.get(0).getAsJsonObject(),"port","part","dimension","local","world","definitions","type");
        else if(!ports.isEmpty() && contacts.isEmpty())gap(item,"PORT_MAPPING_MISSING","缺少实读端口映射 "+ports);
        else if(!contacts.isEmpty())subject.add("contacts",contacts);
        return subject;
    }
    private static void signalReads(JsonObject row,ReadTrace.Inputs inputs,JsonObject item) {
        var ranges=new JsonArray();
        for(var channel:inputs.samples.entrySet())for(var run:channel.getValue()) {
            var segment=obj("port",channel.getKey(),"fromGt",tick(run.first),"fromPhase",phase(run.first),
                    "toGt",tick(run.last),"toPhase",phase(run.last));
            if(run.step>0)segment.addProperty("stepBoundaries",run.step);
            segment.addProperty("readCount",run.step==0?1:1+(run.last-run.first)/run.step);
            if(run.level==null || run.level<0 || run.level>15) {
                segment.addProperty("status","MISSING");
                var missing=segment.deepCopy();
                missing.addProperty("reason","SIGNAL_SAMPLE_MISSING");
                item.getAsJsonArray("gaps").add(missing);
            } else segment.addProperty("level",run.level);
            ranges.add(segment);
        }
        if(!ranges.isEmpty())row.add("samples",ranges);
        if(inputs.window!=null) {
            row.addProperty("fromGt",inputs.window.fromGt());
            row.addProperty("cursorSeq",inputs.window.afterSeq());
            row.addProperty("eventStreamComplete",inputs.window.complete());
            var seq=new JsonArray();
            for(var event:inputs.events)seq.add(event.get("seq"));
            row.add("eventSeq",seq);
        }
    }

    private String state(String trial,ReadTrace.Probe point,long at,String field) {
        var row=samples.get(trial,tick(at),phase(at),point.part(),point.pos());
        if(row==null || row.has("loaded") && !row.get("loaded").getAsBoolean()
                || !row.has("state") || !row.getAsJsonObject("state").has(field))return null;
        return text(row.getAsJsonObject("state"),field);
    }
    private void stateInterval(JsonObject item,ReadTrace.Read read,int ordinal) {
        var point=read.inputs().probes.getFirst();
        String trial=text(item,"trial"),field=text(read.query(),"property"),value=read.value().toString();
        long first=boundary(read.gt(),read.phase()),last=first;
        long end=boundary(spec.trials().get(number(item,"trialIndex")).duration(),"post");
        while(first>0 && value.equals(state(trial,point,first-1,field)))first--;
        while(last<end && value.equals(state(trial,point,last+1,field)))last++;
        var fact=obj("kind","STATE_INTERVAL","basis","observations.json#/spatialSamples","readIndex",ordinal,
                "part",point.part(),"local",xyz(point.pos()),"property",field,"value",value,"stage","timeline",
                "fromGt",tick(first),"fromPhase",phase(first),"toGt",tick(last),"toPhase",phase(last));
        if(first>0) {
            String prior=state(trial,point,first-1,field);
            if(prior!=null) {
                fact.addProperty("previousGt",tick(first-1));
                fact.addProperty("previousPhase",phase(first-1));
                fact.addProperty("previousValue",prior);
            } else fact.addProperty("startReason","MISSING_PREVIOUS_BOUNDARY");
        }
        if(last<end) {
            String next=state(trial,point,last+1,field);
            if(next!=null) {
                fact.addProperty("nextGt",tick(last+1));
                fact.addProperty("nextPhase",phase(last+1));
                fact.addProperty("nextValue",next);
            } else fact.addProperty("endReason","MISSING_NEXT_BOUNDARY");
        }
        item.getAsJsonArray("facts").add(fact);
    }
}
