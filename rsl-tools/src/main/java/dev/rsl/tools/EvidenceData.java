package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import java.util.*;

import static dev.rsl.tools.Arguments.*;
import static dev.rsl.core.Json.obj;

/** Derives a view strictly from the selected evaluation and its recorded inputs. */
final class EvidenceData {
    private final RunIndex.Builder out=new RunIndex.Builder();
    private final JsonObject raw, report;
    private final List<Trial> trials=new ArrayList<>();
    private final Map<String,Integer> trialIds=new HashMap<>();

    private static final class Trial {
        final int index;
        final String id;
        final JsonObject data,history;
        final Map<Integer,List<JsonObject>> byTick=new LinkedHashMap<>(), setup=new LinkedHashMap<>();
        final List<JsonObject> injections=new ArrayList<>();
        final Map<Integer,List<JsonObject>> gaps=new HashMap<>();
        final int planIndex;
        Trial(int index,JsonObject data,Map<String,Integer> ids) {
            this.index=index;
            this.data=data;
            this.id=str(data,"id","default");
            this.planIndex=ids.getOrDefault(id,index);
            this.history=object(data,"history");
            for(var entry:array(data,"setupSpatial"))indexRow(setup,entry.getAsJsonObject(),"gt");
            for(var entry:array(history,"gaps"))indexRow(gaps,entry.getAsJsonObject(),"seq");
        }
        static void indexRow(Map<Integer,List<JsonObject>> table,JsonObject row,String key) {
            table.computeIfAbsent(num(row,key,0),k->new ArrayList<>()).add(row);
        }
        static Set<Pos> coordinates(JsonObject read) {
            var local=array(read,"local");
            if(local.isEmpty())return Set.of();
            var coords=new LinkedHashSet<Pos>();
            if(local.get(0).isJsonPrimitive())coords.add(pos(local));
            else for(var p:local)coords.add(pos(p));
            return coords;
        }
        List<JsonObject> spatial(JsonObject read,Set<Pos> coords,long first,long last,int step) {
            var rows=new ArrayList<JsonObject>();
            String part=str(read,"part","main");
            var index="setup".equals(str(read,"stage",""))?setup:byTick;
            var buckets=tick(first)==tick(last)?List.of(index.getOrDefault(tick(first),List.of())):index.values();
            for(var entries:buckets)for(var row:entries) {
                if(!row.has("gt")||!row.has("pos")||!part.equals(str(row,"part","main")))continue;
                String phase=str(row,"phase","");
                if(!isBoundary(phase))continue;
                long at=boundary(num(row,"gt",0),phase);
                if(at<first||at>last||(at-first)%step!=0)continue;
                if(read.has("dimension")&&row.has("dimension")&&!row.get("dimension").equals(read.get("dimension")))continue;
                if(coords.contains(pos(row.get("pos"))))rows.add(row);
            }
            return rows;
        }
    }

    private EvidenceData(Scenario spec,JsonObject raw,JsonObject report) {
        this.raw=raw;
        this.report=report;
        var plan=new HashMap<String,Integer>();
        for(int i=0;i<spec.trials().size();i++)plan.put(spec.trials().get(i).id(),i);
        for(var element:array(raw,"trials")) {
            var trial=new Trial(trials.size(),element.getAsJsonObject(),plan);
            trialIds.merge(trial.id,trial.index,(a,b)->-1);
            trials.add(trial);
            out.trial(trial.planIndex,trial.id);
        }
        for(var record:array(raw,"injections")) {
            var row=record.getAsJsonObject();
            var trial=trial(row);
            if(trial!=null)trial.injections.add(row);
        }
    }

    static RunIndex.Builder build(Blueprint bp,Scenario spec,JsonObject raw,JsonObject report,JsonObject facts) {
        var data=new EvidenceData(spec,raw,report);
        var problems=new ArrayList<JsonObject>();
        for(var e:array(facts,"problems"))problems.add(e.getAsJsonObject().deepCopy());
        problems.sort(EvidenceView.order());
        var metrics=array(facts,"metrics");
        if(!problems.isEmpty()||!metrics.isEmpty())data.spatial();
        for(var row:problems) {
            var trial=data.trial(row);
            if(trial!=null) {
                data.reads(row,trial);
                data.upstream(row,trial,metrics);
            }
            data.out.add("problems",row);
        }
        for(var item:metrics) {
            var row=item.getAsJsonObject().deepCopy();
            var trial=data.trial(row);
            if(trial!=null)data.reads(row,trial);
            data.out.add("metrics",row);
        }
        data.additional();
        return data.out;
    }

    private static JsonArray array(JsonObject value,String key) {
        return value.has(key)&&value.get(key).isJsonArray()?value.getAsJsonArray(key):new JsonArray();
    }
    private static JsonObject object(JsonObject value,String key) {
        return value.has(key)&&value.get(key).isJsonObject()?value.getAsJsonObject(key):new JsonObject();
    }
    private static int num(JsonObject value,String key,int fallback) {
        return value.has(key)&&value.get(key).isJsonPrimitive()&&value.getAsJsonPrimitive(key).isNumber()
                ?value.get(key).getAsInt():fallback;
    }
    private Trial trial(JsonObject value) {
        String key=str(value,"trial",null);
        int plan=num(value,"trialIndex",-1);
        if(key!=null) {
            int i=trialIds.getOrDefault(key,-1);
            if(i<0)return null;
            Trial found=trials.get(i);
            return plan<0||plan==found.planIndex?found:null;
        }
        if(plan<0)return trials.size()==1?trials.getFirst():null;
        for(var actual:trials)if(actual.planIndex==plan)return actual;
        return null;
    }
    private void spatial() {
        for(var item:array(raw,"spatialSamples")) {
            var row=item.getAsJsonObject();
            var trial=trial(row);
            if(trial!=null)trial.byTick.computeIfAbsent(num(row,"gt",0),k->new ArrayList<>()).add(row);
        }
    }

    private static List<JsonObject> rows(JsonArray arr) {
        var result=new ArrayList<JsonObject>();
        for(var item:arr)if(item.isJsonObject())result.add(item.getAsJsonObject());
        return result;
    }
    private static void share(JsonObject from,JsonObject to) {
        if(!from.has("_evidenceIndex"))return;
        to.add("_evidenceIndex",from.get("_evidenceIndex"));
        to.add("recordCount",from.get("recordCount"));
    }
    private static int eventTime(JsonObject row,String key,int fallback) {
        var time=object(row,"time");
        return num(time,key,num(row,key,fallback));
    }

    /** Count only the object and boundaries selected by this particular reference. */
    private static final class Coverage {
        final String unit;
        final JsonArray gaps=new JsonArray();
        long requested,recorded,usable,gapCount;
        boolean proven=true;
        Coverage(String unit,long requested) {this.unit=unit;this.requested=requested;}
        void gap(long count,String reason,Object... scope) {
            if(count<=0)return;
            gapCount+=count;
            if(gaps.size()>=8)return;
            var item=obj(scope);
            item.addProperty("reason",reason);
            item.addProperty("count",count);
            gaps.add(item);
        }
        String status() {
            if(gapCount>0)return "PARTIAL";
            return proven&&requested>0&&usable==requested?"COMPLETE":"RECORDED";
        }
        JsonObject detail() {
            return obj("scope","REFERENCE","unit",unit,"requested",requested,"recorded",recorded,
                    "usable",usable,"gapCount",gapCount,"gaps",gaps);
        }
    }

    private void attach(JsonObject target,Trial trial,String name,List<JsonObject> records,Coverage coverage) {
        var detail=coverage.detail();
        if(coverage.gapCount>0) {
            target.addProperty("coverage",coverage.status());
            target.add("coverageDetail",detail);
            if(records.isEmpty()&&!target.has("emptyReason"))target.addProperty("emptyReason","MISSING_SAMPLES");
        }
        out.attach(target,trial.planIndex,name,records,coverage.status(),detail);
    }

    private static boolean isBoundary(String phase) { return "pre".equals(phase)||"post".equals(phase); }
    private static int tick(long boundary) { return (int)Math.floorDiv(boundary,2L); }
    private static String phase(long boundary) { return (boundary&1)==0?"pre":"post"; }
    private static List<Integer> xyz(Pos p) { return List.of(p.x(),p.y(),p.z()); }
    private record Probe(long at,Pos pos) {}
    private static String spatialGap(JsonObject read,JsonObject row,Pos expected,Coverage coverage) {
        String op=str(read,"op","");
        if(expected!=null&&row.has("world")&&!expected.equals(pos(row.get("world"))))return "LOCATION_CONTRADICTION";
        if(!op.equals("loaded") && row.has("loaded")&&!yes(row,"loaded",false))return "UNLOADED";
        return switch(op) {
            case "stateAt" -> object(row,"state").has(str(read,"property",""))?null:"PROPERTY_MISSING";
            case "blockAt" -> row.has("block")?null:"MISSING_BLOCK";
            case "quantity" -> !row.has("quantity")?"MISSING_QUANTITY":
                    read.has("item")&&!row.has("stacks")?"MISSING_STACKS":null;
            case "entityCount" -> row.has("entityCounts")?null:"MISSING_ENTITY_COUNTS";
            case "loaded","blockTicking","entityTicking" -> row.has(op)?null:"MISSING_CHUNK_STATE";
            default -> {coverage.proven=false;yield null;}
        };
    }
    private void spatial(JsonObject target,JsonObject read,Trial trial,long first,long last,int step) {
        var coords=Trial.coordinates(read);
        if(coords.isEmpty()||first>last)return;
        var rows=trial.spatial(read,coords,first,last,step);
        var coverage=new Coverage("pointBoundaries",((last-first)/step+1)*coords.size());
        var seen=new HashSet<Probe>();
        String part=str(read,"part","main");
        var locations=new HashMap<Pos,Pos>();
        var local=array(read,"local");
        var world=array(read,"world");
        if(!local.get(0).isJsonPrimitive()&&local.size()==world.size())
            for(int i=0;i<local.size();i++)locations.put(pos(local.get(i)),pos(world.get(i)));
        for(var row:rows) {
            long at=boundary(num(row,"gt",0),str(row,"phase",""));
            Pos point=pos(row.get("pos"));
            String reason;
            if(!seen.add(new Probe(at,point)))reason="DUPLICATE_PROBE";
            else {
                coverage.recorded++;
                reason=spatialGap(read,row,locations.get(point),coverage);
            }
            if(reason==null)coverage.usable++;
            else coverage.gap(1,reason,"part",part,"local",xyz(point),"gt",tick(at),"phase",phase(at));
        }
        long missing=coverage.requested-coverage.recorded;
        for(long at=first;at<=last&&missing>0&&coverage.gaps.size()<8;at+=step)for(var point:coords) {
            if(coverage.gaps.size()>=8)break;
            if(seen.contains(new Probe(at,point)))continue;
            coverage.gap(1,"UNSAMPLED","part",part,"local",xyz(point),"gt",tick(at),"phase",phase(at));
            missing--;
        }
        coverage.gapCount+=missing;
        boolean setup="setup".equals(str(read,"stage",""));
        attach(target,trial,setup?"setupSpatial":"spatialSamples",rows,coverage);
    }

    /** The evaluator records only completed comparisons. A later missing operand
     * can leave the successful left clause as the last one in that list. */
    private static List<JsonObject> operands(JsonObject row,JsonArray reads) {
        var selected=new ArrayList<JsonObject>();
        var comparison=object(row,"comparison");
        var left=object(comparison,"leftReads");
        var right=object(comparison,"rightReads");
        int start=num(left,"offset",-1),split=num(right,"offset",-1),count=num(right,"count",-1);
        int end=start>=0&&split>=start&&num(left,"count",-1)==split-start&&count>=0&&count<=reads.size()-split
                ?split+count:-1;
        int evaluated=eventTime(row,"evaluatedGt",num(row,"gt",Integer.MIN_VALUE));
        for(int i=Math.max(0,end);i<reads.size();i++) {
            var read=reads.get(i).getAsJsonObject();
            if(evaluated==Integer.MIN_VALUE||num(read,"gt",evaluated)==evaluated)selected.add(read);
        }
        if(end>=0) {
            if(!selected.isEmpty()) {
                if(!row.has("comparisons"))row.add("comparisons",Json.GSON.toJsonTree(List.of(comparison)));
                row.remove("comparison");
            } else {
                for(int i=start;i<end;i++)selected.add(reads.get(i).getAsJsonObject());
                return selected;
            }
        }
        if("INCONCLUSIVE".equals(str(row,"status",""))) {
            var missing=selected.stream().filter(r->"MISSING".equals(str(r,"outcome",""))).toList();
            if(!missing.isEmpty())return missing;
        }
        return selected;
    }

    private static void subject(JsonObject row,List<JsonObject> active) {
        var target=object(row,"object");
        if(target.isEmpty())return;
        // A product-specific count and a count of every item can share the same cells.
        // Compare all recorded subject fields, not just the location or a subset of keys.
        var candidates=target.has("objects")?new LinkedHashSet<>(rows(array(target,"objects"))):Set.of(target);
        var fields=new LinkedHashSet<String>();
        for(var candidate:candidates)fields.addAll(candidate.keySet());
        var selected=new LinkedHashSet<JsonObject>();
        for(var read:active) {
            var sources="slot".equals(str(read,"op",""))?rows(array(read,"capturedReads")):List.of(read);
            for(var source:sources) {
                var projection=new JsonObject();
                for(String key:fields)if(source.has(key))projection.add(key,source.get(key));
                if(candidates.contains(projection))selected.add(projection);
            }
        }
        if(selected.isEmpty())row.remove("object");
        else if(selected.size()==1)row.add("object",selected.getFirst());
        else row.add("object",obj("objects",selected));
    }

    private static LinkedHashSet<String> ports(List<JsonObject> active) {
        var names=new LinkedHashSet<String>();
        for(var read:active) {
            var records=array(read,"samples");
            if(records.isEmpty())records=array(read,"contacts");
            if(records.isEmpty()&&read.has("port"))names.add(str(read,"port",""));
            for(var v:records) {
                if(v.isJsonObject())names.add(str(v.getAsJsonObject(),"port",""));
            }
        }
        names.remove("");
        return names;
    }

    private void reads(JsonObject row,Trial trial) {
        var reads=array(row,"readSet");
        var gaps=array(row,"gaps");
        boolean expression=row.has("operator");
        var active=expression?operands(row,reads):List.<JsonObject>of();
        if(expression)subject(row,active);
        for(var rawRead:reads) {
            var read=rawRead.getAsJsonObject();
            int gt=num(read,"gt",eventTime(row,"evaluatedGt",0));
            int from=num(read,"fromGt",gt),to=num(read,"toGt",gt);
            String op=str(read,"op","");
            if("inject".equals(op)) {
                int i=num(read,"trialInjectionIndex",-1);
                if(i>=0&&i<trial.injections.size())
                    out.attach(read,trial.planIndex,"injections",List.of(trial.injections.get(i)),"RECORDED");
            } else if("slot".equals(op)) {
                int i=num(read,"evaluationIndex",-1);
                var evaluations=array(trial.data,"evaluations");
                if(i>=0&&i<evaluations.size())
                    out.attach(read,trial.planIndex,"evaluations",List.of(evaluations.get(i).getAsJsonObject()),"RECORDED");
            } else if(read.has("eventSeq")) {
                var captured=events(read,trial);
                var requested=new LinkedHashSet<Integer>();
                for(var seq:array(read,"eventSeq"))requested.add(seq.getAsInt());
                var coverage=new Coverage("eventSeq",requested.size());
                coverage.proven=read.has("eventStreamComplete");
                if(coverage.proven&&!yes(read,"eventStreamComplete",false))coverage.gap(1,"INCOMPLETE_EVENT_STREAM");
                for(var event:captured) {
                    int seq=num(event,"seq",-1);
                    if(requested.remove(seq)) {coverage.recorded++;coverage.usable++;}
                    else coverage.gap(1,"DUPLICATE_EVENT","seq",seq);
                }
                for(int seq:requested)coverage.gap(1,"MISSING_EVENT","seq",seq);
                if(captured.isEmpty())read.addProperty("emptyReason",!coverage.proven?"EVENT_COVERAGE_UNKNOWN":
                        coverage.gapCount==0?"NO_MATCHING_EVENT":"INCOMPLETE_EVENT_STREAM");
                attach(read,trial,"events",captured,coverage);
                if(!array(read,"samples").isEmpty()) {
                    var support=obj("stage",str(read,"stage","timeline"));
                    support.add("samples",read.get("samples"));
                    signal(support,trial,from,to,null);
                    support.remove("samples");
                    if(support.has("_evidenceIndex")||support.has("coverageDetail"))read.add("boundaries",support);
                }
            } else if(!array(read,"samples").isEmpty()||read.has("port")||read.has("contacts")) {
                signal(read,trial,from,to,str(read,"phase",null));
            } else if(read.has("local")) {
                String phase=str(read,"phase","");
                spatial(read,read,trial,boundary(from,phase),boundary(to,isBoundary(phase)?phase:"post"),isBoundary(phase)?2:1);
            } else if(read.has("cursorSeq")) {
                var window=events(read,trial);
                out.attach(read,trial.planIndex,"events",window,read.has("eventStreamComplete")&&
                        !yes(read,"eventStreamComplete",false)?"PARTIAL":"RECORDED");
            }
            if(!expression&&!row.has("_evidenceIndex"))share(read,row);
        }
        // Multiple active operands keep their own evidence. There is no unique primary side.
        if(active.size()==1) {
            var primary=active.getFirst();
            share(primary,row);
            if(!row.has("_evidenceIndex")&&"NO_MATCHING_EVENT".equals(str(primary,"emptyReason","")))
                share(object(primary,"boundaries"),row);
        }
        for(var v:array(row,"facts")) {
            var fact=v.getAsJsonObject();
            int index=num(fact,"readIndex",-1);
            if(index<0||index>=reads.size())continue;
            var read=reads.get(index).getAsJsonObject();
            if("STATE_INTERVAL".equals(str(fact,"kind",""))) {
                long first=boundary(num(fact,"fromGt",0),str(fact,"fromPhase","pre"));
                long last=boundary(num(fact,"toGt",0),str(fact,"toPhase","post"));
                if(fact.has("previousGt")||fact.has("startReason"))first--;
                if(fact.has("nextGt")||fact.has("endReason"))last++;
                spatial(fact,read,trial,first,last,1);
            }
            if(!fact.has("_evidenceIndex"))share(read,fact);
            if(!expression&&!row.has("_evidenceIndex"))share(fact,row);
        }
        for(var v:gaps)if(v.isJsonObject()) {
            var gap=v.getAsJsonObject();
            if(!gap.has("reason"))continue;
            for(var g:trial.gaps.getOrDefault(num(gap,"seq",0),List.of())) {
                if(gap.equals(g)||gap.has("seq")&&Objects.equals(g.get("seq"),gap.get("seq"))&&
                    Objects.equals(g.get("reason"),gap.get("reason"))&&Objects.equals(g.get("detail"),gap.get("detail"))) {
                    out.attach(gap,trial.planIndex,"history.gaps",List.of(g),"RECORDED_GAP");
                    if(!expression&&!row.has("_evidenceIndex"))share(gap,row);
                    break;
                }
            }
        }
        var history=object(row,"window");
        if(history.has("cursorSeq")||history.has("throughSeq")) {
            var refs=new JsonArray();
            // A ledger cursor is shared by inventory transfers and entity facts.
            // Unrelated circuit transitions may interleave in the native stream.
            for(String kind:List.of("events","facts")) {
                var events=events(history,array(trial.history,kind));
                if(events.isEmpty())continue;
                var context=obj("kind","history."+kind,"basis","observations.json#/trials/history/"+kind);
                out.attach(context,trial.planIndex,"history."+kind,events,"RECORDED");
                refs.add(context);
                if(!expression&&!row.has("_evidenceIndex"))share(context,row);
            }
            if(!refs.isEmpty())row.add("eventWindow",refs);
            else row.addProperty("eventWindowReason",gaps.isEmpty()?"NO_RECORDED_EVENT":"INCOMPLETE_HISTORY");
        }
        var selectedPorts=ports(active);
        if((row.has("port")||!array(row,"ports").isEmpty())&&(!expression||!selectedPorts.isEmpty())) {
            int gt=eventTime(row,"evaluatedGt",num(row,"gt",0));
            int first=eventTime(row,"firstViolationGt",gt);
            int start=eventTime(row,"startGt",Math.min(gt,first));
            int end=Math.max(gt,eventTime(row,"observedGt",gt));
            int from=Math.min(start,first);
            if(from> -num(trial.data,"warmup",0))from--;
            var window=obj("kind","PORT_WINDOW","stage",str(row,"stage","timeline"),"fromGt",from,"toGt",end);
            if(expression) {
                if(selectedPorts.size()==1)window.addProperty("port",selectedPorts.getFirst());
                else window.add("ports",Json.GSON.toJsonTree(selectedPorts));
            } else if(row.has("port"))window.add("port",row.get("port"));
            else window.add("ports",row.get("ports"));
            signal(window,trial,from,end,null);
            if(window.has("_evidenceIndex")||window.has("coverageDetail")) {
                row.add("waveform",window);
                if(!expression&&!row.has("_evidenceIndex"))share(window,row);
            }
        }
    }

    private static long boundary(int tick,String phase) {
        return 2L*tick+("post".equals(phase)?1:0);
    }
    private static List<JsonObject> events(JsonObject window,Trial trial) {
        return events(window,array(trial.data,"events"));
    }
    private static List<JsonObject> events(JsonObject window,JsonArray source) {
        int after=num(window,"cursorSeq",-1),through=num(window,"throughSeq",Integer.MAX_VALUE);
        int start=num(window,"fromGt",Integer.MIN_VALUE),end=num(window,"toGt",num(window,"gt",Integer.MAX_VALUE));
        String phase=str(window,"toPhase",str(window,"phase",""));
        String stage=str(window,"stage","");
        var chosen=new HashSet<Integer>();
        for(var s:array(window,"eventSeq"))chosen.add(s.getAsInt());
        var records=new ArrayList<JsonObject>();
        for(var v:source) {
            var event=v.getAsJsonObject();
            int tick=num(event,"gt",0),seq=num(event,"seq",-1);
            if(tick<start||tick>end||seq<=after||seq>through)continue;
            if(window.has("eventSeq")&&!chosen.contains(seq))continue;
            if(!stage.isEmpty()&&"setup".equals(stage)!=
                    "setup".equals(str(event,"stage",tick<0?"setup":"timeline")))continue;
            if(!phase.isEmpty()&&!observedBy(event,end,phase))continue;
            records.add(event);
        }
        return records;
    }
    private record PortRead(long at,String port) {}
    // One boundary can have hundreds of unrelated contacts. Keep only the
    // ports read at that boundary and the position in the unmodified array.
    private static JsonObject signalRecord(JsonObject sample,int position,Set<String> ports) {
        if(ports.isEmpty())return sample;
        var row=new JsonObject();
        row.addProperty("sourceIndex",position);
        for(var entry:sample.entrySet()) {
            String field=entry.getKey();
            if(!field.equals("values")&&!field.equals("contacts")&&!field.equals("drivers")) {
                row.add(field,entry.getValue());
                continue;
            }
            var part=new JsonObject();
            var values=entry.getValue().getAsJsonObject();
            for(var p:ports)if(values.has(p))part.add(p,values.get(p));
            row.add(field,part);
        }
        return row;
    }
    private void signal(JsonObject ref,Trial trial,int from,int to,String phase) {
        String name="setup".equals(str(ref,"stage",""))?"setupSamples":"samples";
        var segments=array(ref,"samples");
        var requested=new TreeSet<String>();
        if(ref.has("port"))requested.add(str(ref,"port",""));
        else for(var p:array(ref,"ports"))requested.add(p.getAsString());
        for(var c:array(ref,"contacts"))if(c.isJsonObject()&&c.getAsJsonObject().has("port"))
            requested.add(str(c.getAsJsonObject(),"port",""));
        if(segments.isEmpty()&&requested.isEmpty())return;
        var windows=new LinkedHashMap<Long,Set<String>>();
        var missing=new HashSet<PortRead>();
        for(var v:segments) {
            var segment=v.getAsJsonObject();
            boolean absent="MISSING".equals(str(segment,"status",""));
            String port=str(segment,"port","");
            long start=boundary(num(segment,"fromGt",from),str(segment,"fromPhase","pre"));
            long stop=boundary(num(segment,"toGt",to),str(segment,"toPhase","post"));
            int step=Math.max(1,num(segment,"stepBoundaries",1));
            for(long b=start;b<=stop;b+=step) {
                windows.computeIfAbsent(b,k->new TreeSet<>()).add(port);
                if(absent)missing.add(new PortRead(b,port));
            }
        }
        int stride=isBoundary(phase)?2:1;
        long first=boundary(from,phase),last=boundary(to,isBoundary(phase)?phase:"post");
        long times=last<first?0:(last-first)/stride+1;
        var coverage=new Coverage("portBoundaries",segments.isEmpty()?times*requested.size():
                windows.values().stream().mapToLong(Set::size).sum());
        var matched=new HashSet<Long>();
        var samples=new ArrayList<JsonObject>();
        var source=array(trial.data,name);
        for(int i=0;i<source.size();i++) {
            var sample=source.get(i).getAsJsonObject();
            if(!sample.has("gt")||!isBoundary(str(sample,"phase","")))continue;
            int tick=num(sample,"gt",0);
            long b=boundary(tick,str(sample,"phase",""));
            Set<String> ports=requested;
            if(!segments.isEmpty()) {
                ports=windows.get(b);
                if(ports==null)continue;
            } else if(tick<from||tick>to||phase!=null&&!phase.equals(str(sample,"phase",null)))continue;
            boolean unique=matched.add(b),found=false;
            if(!unique)coverage.gap(1,"DUPLICATE_BOUNDARY","gt",tick,"phase",phase(b));
            // AssertionRead uses values, not the contact or driver sharing the same name.
            var values=object(sample,"values");
            for(var p:ports) {
                boolean present=values.has(p)&&!values.get(p).isJsonNull();
                found|=present;
                if(!unique)continue;
                if(present)coverage.recorded++;
                int level=present?values.get(p).getAsInt():-1;
                if(level<0||level>15||!missing.isEmpty()&&missing.contains(new PortRead(b,p)))
                    coverage.gap(1,"SIGNAL_SAMPLE_MISSING","port",p,"gt",tick,"phase",phase(b));
                else coverage.usable++;
            }
            if(found)samples.add(signalRecord(sample,i,ports));
        }
        if(!segments.isEmpty()) {
            for(var e:windows.entrySet())if(!matched.contains(e.getKey()))
                coverage.gap(e.getValue().size(),"BOUNDARY_MISSING","gt",tick(e.getKey()),"phase",phase(e.getKey()),
                        "port",e.getValue().iterator().next());
        } else {
            long absent=times-matched.size();
            for(long b=first;b<=last&&absent>0&&coverage.gaps.size()<8;b+=stride)if(!matched.contains(b)) {
                coverage.gap(requested.size(),"BOUNDARY_MISSING","gt",tick(b),"phase",phase(b),"port",requested.first());
                absent--;
            }
            coverage.gapCount+=absent*requested.size();
        }
        attach(ref,trial,name,samples,coverage);
    }

    /** A compressed channel interval is usable only while its entire corridor is visible. */
    private void contact(JsonObject target,Trial trial,JsonObject channel) {
        var intervals=rows(array(channel,"intervals"));
        int points=array(channel,"world").size();
        int duration=num(trial.data,"duration",-1),declared=num(channel,"samples",-1);
        var coverage=new Coverage("contactBoundaries",duration>=0?2L*(duration+1L):Math.max(0,declared));
        coverage.proven=duration>=0&&declared>=0&&points>0;
        long next=0;
        boolean timed=true;
        for(var span:intervals) {
            if(!span.has("gt")||!span.has("throughGt")||!isBoundary(str(span,"phase",""))
                    ||!isBoundary(str(span,"throughPhase",""))) {
                timed=false;coverage.proven=false;
            }
            long start=boundary(num(span,"gt",0),str(span,"phase",""));
            long stop=boundary(num(span,"throughGt",tick(start)),str(span,"throughPhase",phase(start)));
            if(timed&&start>next)coverage.gap(start-next,"BOUNDARY_MISSING","gt",tick(next),"phase",phase(next));
            if(timed&&(start<next||stop<start))
                coverage.gap(1,"CONTACT_INTERVAL_CONFLICT","gt",tick(start),"phase",phase(start));
            long count=Math.max(1,stop-start+1);
            next=stop+1;
            coverage.recorded+=count;
            var cells=array(span,"cells");
            String reason=points>0&&cells.size()!=points?"CONTACT_SAMPLE_MISSING":null;
            int missing=-1;
            for(int i=0;i<cells.size();i++) {
                var cell=cells.get(i).getAsJsonObject();
                if(!cell.has("loaded"))coverage.proven=false;
                else if(!yes(cell,"loaded",false)) {reason="UNLOADED";missing=i;break;}
            }
            if(reason==null)coverage.usable+=count;
            else coverage.gap(count,reason,"gt",tick(start),"phase",phase(start),"throughGt",tick(stop),
                    "throughPhase",phase(stop),"cellIndex",missing<0?null:missing);
        }
        if(timed && next<coverage.requested)
            coverage.gap(coverage.requested-next,"BOUNDARY_MISSING","gt",tick(next),"phase",phase(next));
        if(timed && coverage.gapCount==0 && (declared>=0&&coverage.recorded!=declared
                ||duration>=0&&coverage.recorded!=coverage.requested))coverage.gap(1,"CONTACT_SAMPLE_COUNT_CONFLICT");
        attach(target,trial,"contactEvidence.intervals",intervals,coverage);
    }

    private void site(Trial trial,JsonObject site,String basis) {
        var result=obj("name","site","basis",basis,"status",str(site,"status","UNKNOWN"));
        for(String k:List.of("unknown","conflicts","rules","assumptions","seed","minY","maxY"))
            if(site.has(k))result.add(k,site.get(k).deepCopy());
        if(trial==null)result.addProperty("scope","AGGREGATE");
        else {
            result.addProperty("scope","TRIAL");
            result.addProperty("trial",trial.id);
            result.addProperty("trialIndex",trial.planIndex);
            if(site.isEmpty())result.addProperty("emptyReason","MISSING_TRIAL_SITE");
            else out.attach(result,trial.planIndex,"site.chunks",rows(array(site,"chunks")),"RECORDED");
        }
        out.add("conditions",result);
    }

    private void transport(JsonObject summary,Trial trial) {
        var operations=rows(array(trial.history,"operations"));
        out.attach(summary,trial.planIndex,"history.operations",operations,"RECORDED");
        // An operation and its slot changes carry different native sequence and step numbers.
        var ids=new HashSet<String>();
        for(var operation:operations) {
            if(!Set.of("hopper","hopperPull","hopperPickup","take").contains(str(operation,"kind","")))continue;
            String id=str(operation,"operation",null);
            if(id!=null)ids.add(id);
        }
        var events=new ArrayList<JsonObject>();
        if(!ids.isEmpty())for(var value:array(trial.history,"events")) {
            var event=value.getAsJsonObject();
            if(ids.contains(str(event,"operation",null)) &&
                    Set.of("move","pickup","transfer").contains(str(event,"kind","")))events.add(event);
        }
        var related=obj("kind","history.events","joinBy",List.of("trial","operation"),"recordCount",events.size());
        if(events.isEmpty())related.addProperty("emptyReason",ids.isEmpty()?"NO_TRANSPORT_OPERATION_ID":"NO_LINKED_MOVEMENT");
        else out.attach(related,trial.planIndex,"history.events",events,"RECORDED");
        summary.add("relatedEvents",related);
    }

    private void additional() {
        var environment=object(report,"environment");
        for(var entry:object(environment,"conditions").entrySet()) {
            var item=obj("name",entry.getKey(),"basis","environment.conditions");
            item.add("requirement",entry.getValue().deepCopy());
            out.add("conditions",item);
        }
        var sites=object(raw,"sitesByTrial");
        if(sites.isEmpty()) {
            var aggregate=object(raw,"site");
            if(!aggregate.isEmpty())site(trials.size()==1?trials.getFirst():null,aggregate,"observations.json#/site");
        } else for(var trial:trials) {
            if(trialIds.get(trial.id)<0) {
                out.add("conditions",obj("name","site","status","UNKNOWN","trial",trial.id,
                        "basis","observations.json#/sitesByTrial","emptyReason","AMBIGUOUS_TRIAL_ID"));
                continue;
            }
            String escaped=trial.id.replace("~","~0").replace("/","~1");
            site(trial,object(sites,trial.id),"observations.json#/sitesByTrial/"+escaped);
        }
        for(String name:List.of("playerParticipation","players","chunkActivity","chunkCommands","injections","transfers")) {
            if(array(raw,name).isEmpty())continue;
            var grouped=new LinkedHashMap<Trial,List<JsonObject>>();
            for(var v:array(raw,name)) {
                var record=v.getAsJsonObject();
                Trial trial=trial(record);
                if(trial!=null)grouped.computeIfAbsent(trial,k->new ArrayList<>()).add(record);
            }
            grouped.forEach((trial,records)->{
                var info=obj("name",name,"trial",trial.id,"trialIndex",trial.planIndex,"basis","observations.json#/"+name);
                out.attach(info,trial.planIndex,name,records,"RECORDED");
                out.add("conditions",info);
            });
        }
        for(var trial:trials) {
            for(var gap:array(trial.history,"gaps")) {
                var info=gap.getAsJsonObject().deepCopy();
                info.addProperty("trial",trial.id);
                info.addProperty("trialIndex",trial.planIndex);
                out.attach(info,trial.planIndex,"history.gaps",List.of(gap.getAsJsonObject()),"RECORDED_GAP");
                out.add("gaps",info);
            }
            for(String key:List.of("events","facts","operations","motion","endingInventory")) {
                var values=rows(array(trial.history,key));
                if(values.isEmpty())continue;
                var info=obj("kind","history."+key,"trial",trial.id,"trialIndex",trial.planIndex,"unit","record");
                var counts=new TreeMap<String,Integer>();
                for(var value:values)counts.merge(str(value,"kind",key),1,Integer::sum);
                info.add("byKind",Json.GSON.toJsonTree(counts));
                out.attach(info,trial.planIndex,"history."+key,values,"RECORDED");
                out.add("metrics",info);
            }
            for(var value:array(trial.data,"skipped")) {
                var condition=obj("name","skipped","trial",trial.id,"trialIndex",trial.planIndex,
                                  "basis","observations.json#/trials/"+trial.index+"/skipped");
                condition.add("detail",value.deepCopy());
                out.add("conditions",condition);
            }
            for(var entry:array(trial.data,"contactEvidence")) {
                var contact=entry.getAsJsonObject();
                var info=obj("kind","contact","trial",trial.id,"trialIndex",trial.planIndex);
                for(String k:List.of("from","to","part","world","dimension","samples","medium"))
                    if(contact.has(k))info.add(k,contact.get(k).deepCopy());
                contact(info,trial,contact);
                out.add("metrics",info);
            }
        }
        for(String key:List.of("uncovered","unexecuted")) {
            int index=0;
            for(var value:array(report,key)) {
                var condition=obj("name",key,"basis","report.json#/"+key+"/"+index++);
                condition.add("detail",value.deepCopy());
                if(value.isJsonObject()&&value.getAsJsonObject().has("trial")) {
                    var trial=trial(value.getAsJsonObject());
                    if(trial!=null) {
                        condition.addProperty("trial",trial.id);
                        condition.addProperty("trialIndex",trial.planIndex);
                    } else condition.add("trial",value.getAsJsonObject().get("trial"));
                }
                out.add("conditions",condition);
            }
        }
        for(String field:List.of("transport","farmSamples","sampleCoverage")) {
            int index=0;
            for(var value:array(report,field)) {
                if(!value.isJsonObject())continue;
                var summary=value.getAsJsonObject().deepCopy();
                summary.addProperty("kind",field);
                summary.addProperty("basis","report.json#/"+field+"/"+index++);
                var trial=trial(summary);
                if(trial!=null) {
                    summary.addProperty("trialIndex",trial.planIndex);
                    if(field.equals("transport"))transport(summary,trial);
                }
                out.add("sampleCoverage".equals(field)?"conditions":"metrics",summary);
            }
        }
        var seen=new HashSet<String>();
        int index=0;
        for(var element:array(report,"obligations")) {
            var obligation=element.getAsJsonObject();
            String pointer="report.json#/obligations/"+index++;
            String id=str(obligation,"candidateCheckId",str(obligation,"id",pointer));
            if(!seen.add(id))continue;
            for(var entry:array(obligation,"measurements")) {
                var data=entry.getAsJsonObject();
                if(!"portOffset".equals(str(data,"kind","")))continue;
                var measure=data.deepCopy();
                measure.addProperty("basis",pointer+"/measurements");
                for(String key:List.of("scope","status","source","comparison","limit"))
                    if(obligation.has(key))measure.add(key,obligation.get(key).deepCopy());
                out.add("metrics",measure);
            }
            for(var row:array(obligation,"trials")) {
                var summary=row.getAsJsonObject();
                var trial=trial(summary);
                if(trial==null)continue;
                for(var entry:array(summary,"observations")) {
                    if(!entry.isJsonObject()||!"motion".equals(str(entry.getAsJsonObject(),"kind","")))continue;
                    var motion=entry.getAsJsonObject().deepCopy();
                    motion.addProperty("trial",trial.id);
                    motion.addProperty("trialIndex",trial.planIndex);
                    motion.addProperty("reportPosition",pointer+"/trials");
                    for(var channel:array(trial.data,"contactEvidence")) {
                        var path=channel.getAsJsonObject();
                        if(path.has("from")&&path.has("to")&&path.get("from").equals(obligation.get("sourcePath"))&&
                                path.get("to").equals(obligation.get("destinationPath"))) {
                            contact(motion,trial,path);
                            break;
                        }
                    }
                    out.add("metrics",motion);
                }
            }
        }
    }

    private record Supply(String ingredient, String product) {}
    private static boolean observedBy(JsonObject event,int end,String phase) {
        int gt=num(event,"gt",Integer.MAX_VALUE);
        if(gt!=end)return gt<end;
        String sample=dev.rsl.history.TrialArchive.samplePhase(event,"");
        return sample.equals("pre")&&Set.of("pre","post").contains(phase)||
                sample.equals("post")&&"post".equals(phase);
    }
    private static String holder(String part,Pos pos) { return part+"@"+pos.x()+","+pos.y()+","+pos.z(); }
    private static String cell(String slot) { int i=slot.indexOf('#');return i<0?slot:slot.substring(0,i); }

    /** Follow recorded product flow backwards. A link points to a candidate cause, never an inferred transfer. */
    private void upstream(JsonObject row,Trial trial,JsonArray metrics) {
        var comparison=object(row,"comparison");
        if(!"FAIL".equals(str(row,"status","")) || !comparison.has("delta")||
                !comparison.get("delta").isJsonPrimitive()||!comparison.getAsJsonPrimitive("delta").isNumber()||
                comparison.get("delta").getAsDouble()>=0)return;
        var changes=array(trial.history,"events");
        if(changes.isEmpty())return;
        // An earlier, satisfied clause or polling attempt may have read a different output.
        // Only the observed operand of this comparison can support its upstream diagnosis.
        String operand=switch(str(comparison,"targetSide","")) {
            case "right" -> "leftReads";
            case "left" -> "rightReads";
            default -> null;
        };
        if(operand==null)return;
        var reads=array(row,"readSet");
        var slice=object(comparison,operand);
        int offset=num(slice,"offset",-1),count=num(slice,"count",0);
        if(offset<0||count<=0||count>reads.size()-offset)return;
        for(int readIndex=offset;readIndex<offset+count;readIndex++) {
            var read=reads.get(readIndex).getAsJsonObject();
            String product=str(read,"item",null);
            if(product==null||!"quantity".equals(str(read,"op","")))continue;
            int end=num(read,"gt",eventTime(row,"evaluatedGt",0));
            String phase=str(read,"phase","");
            if(!Set.of("pre","post").contains(phase)||"setup".equals(str(read,"stage","")))continue;
            var targets=new HashSet<String>();
            for(var position:array(read,"local")) if(!position.isJsonPrimitive())
                targets.add(holder(str(read,"part","main"),pos(position)));
            if(targets.isEmpty())continue;
            var path=new HashSet<String>();
            var branches=new LinkedHashMap<Supply,Set<String>>();
            for(int i=changes.size()-1;i>=0;i--) {
                var e=changes.get(i).getAsJsonObject();
                if(!observedBy(e,end,phase))continue;
                String to=str(e,"to",""),from=str(e,"from","");
                if(!targets.contains(cell(to))&&!path.contains(to))continue;
                if(from.isEmpty())continue;
                if("move".equals(str(e,"kind","")) && product.equals(str(e,"item","")))path.add(from);
                if("convert".equals(str(e,"kind",""))&&product.equals(str(e,"outputItem",""))&&e.has("item")) {
                    var key=new Supply(str(e,"item",""),product);
                    branches.computeIfAbsent(key,k->new TreeSet<>()).add(from);
                }
            }
            for(var branch:branches.entrySet())distribution(row,trial,metrics,readIndex,end,phase,branch.getKey(),branch.getValue());
        }
    }

    private void distribution(JsonObject row,Trial trial,JsonArray metrics,int readIndex,int end,String phase,Supply type,Set<String> sources) {
        var moves=new ArrayList<JsonObject>();
        var totals=new TreeMap<String,Long>();
        for(var v:array(trial.history,"events")) {
            var e=v.getAsJsonObject();
            String target=str(e,"to","");
            if(!sources.contains(target)||!type.ingredient.equals(str(e,"item",""))||!observedBy(e,end,phase))continue;
            if(!Set.of("move","inject").contains(str(e,"kind","")))continue;
            moves.add(e);
            totals.merge(target,(long)num(e,"count",0),Long::sum);
        }
        if(moves.isEmpty())return;
        var facts=array(row,"facts");
        var feed=obj("kind","OBSERVED_ARRIVALS","readIndex",readIndex,"item",type.ingredient,"outputItem",type.product,
            "throughGt",end,"throughPhase",phase,"byInput",totals,"unit","item","basis","history.events",
            "scope","OBSERVED_OUTPUT_PATHS","limitation","仅含已有产物沿记录到达目标的输入。尚无产物的支路需要另查。");
        out.attach(feed,trial.planIndex,"history.events",moves,"RECORDED");
        facts.add(feed);
        var holders=new HashSet<String>();
        for(var source:sources)holders.add(cell(source));
        var seen=new LinkedHashSet<Long>();
        for(var metric:metrics) {
            var m=metric.getAsJsonObject();
            if(trial(m)!=trial)continue;
            for(var entry:array(m,"readSet")) {
                var read=entry.getAsJsonObject();
                if(!type.ingredient.equals(str(read,"item","")))continue;
                int tick=num(read,"gt",-1);
                String at=str(read,"phase","post");
                if(tick<0||"setup".equals(str(read,"stage",""))||boundary(tick,at)>=boundary(end,phase)
                        ||!seen.add(boundary(tick,at)))continue;
                stock(row,trial,holders,type.ingredient,tick,at,readIndex,true);
            }
        }
        stock(row,trial,holders,type.ingredient,end,phase,readIndex,true);
        // Inventory at an independent probe can reveal a stationary load even
        // when no conversion or product transfer from that source was observed.
        var outside=new LinkedHashSet<String>();
        for(var v:metrics) {
            var metric=v.getAsJsonObject();
            if(trial(metric)!=trial)continue;
            for(var entry:array(metric,"readSet")) {
                var read=entry.getAsJsonObject();
                if(!type.ingredient.equals(str(read,"item",""))||"setup".equals(str(read,"stage",""))
                        ||boundary(num(read,"gt",Integer.MAX_VALUE),str(read,"phase","post"))>boundary(end,phase))continue;
                for(var p:array(read,"local"))if(!p.isJsonPrimitive())
                    outside.add(holder(str(read,"part","main"),pos(p)));
            }
        }
        outside.removeAll(holders);
        if(!outside.isEmpty())stock(row,trial,outside,type.ingredient,end,phase,readIndex,false);
        if(totals.size()>1&&new HashSet<>(totals.values()).size()>1) {
            var hypothesis=obj("claim","已观测到的各路接料量不同，可能影响限时产出",
                    "support","OBSERVED_ARRIVALS","readIndex",readIndex,"item",type.ingredient,
                    "alternatives",List.of("供能或启动时刻不同","产物滞留在输出路径"),
                    "verify","对照各路接料、转换与出料时间，再核查未达件和供能。仅凭接料差异不能确定原因。");
            share(feed,hypothesis);
            array(row,"hypotheses").add(hypothesis);
        }
    }

    private void stock(JsonObject row,Trial trial,Set<String> sources,String item,int gt,String phase,int readIndex,boolean confirmed) {
        var matched=new ArrayList<JsonObject>();
        var remaining=new TreeMap<String,Integer>();
        var coverage=new Coverage("holders",sources.size());
        var seen=new HashSet<String>();
        for(var sample:trial.byTick.getOrDefault(gt,List.of())) {
            if(!sample.has("pos")||!phase.equals(str(sample,"phase","")))continue;
            String holder=holder(str(sample,"part","main"),pos(sample.get("pos")));
            if(!sources.contains(holder))continue;
            matched.add(sample);
            if(!seen.add(holder)) {
                coverage.gap(1,"DUPLICATE_PROBE","holder",holder,"gt",gt,"phase",phase);
                continue;
            }
            coverage.recorded++;
            if(!yes(sample,"loaded",false)||!sample.has("stacks")) {
                String reason=!sample.has("loaded")?"MISSING_CHUNK_STATE":!yes(sample,"loaded",false)?"UNLOADED":"MISSING_STACKS";
                coverage.gap(1,reason,"holder",holder,"gt",gt,"phase",phase);
                continue;
            }
            coverage.usable++;
            int amount=0;
            for(var v:array(sample,"stacks")) {
                var stack=v.getAsJsonObject();
                if(item.equals(str(stack,"id","")))amount+=num(stack,"count",0);
            }
            remaining.put(holder,amount);
        }
        if(remaining.isEmpty())return;
        for(String source:sources)if(!seen.contains(source))
            coverage.gap(1,"UNSAMPLED","holder",source,"gt",gt,"phase",phase);
        var point=obj("kind","OBSERVED_STOCK","readIndex",readIndex,"gt",gt,"phase",phase,"item",item,"byHolder",remaining,
                      "unit","item","basis","spatialSamples.stacks","scope",confirmed?"OBSERVED_OUTPUT_PATHS":"INDEPENDENT_PROBE");
        attach(point,trial,"spatialSamples",matched,coverage);
        array(row,"facts").add(point);
    }
}
