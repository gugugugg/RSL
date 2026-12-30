package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.history.TrialArchive;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.ComparisonView.*;

/** Match actions by their original identity, edges by native sequence, and checks by their bound source and time. */
final class ComparisonTrial {
    final ComparisonView view;
    final String id;
    private final int index;
    private final JsonObject raw;
    private final Map<Integer,JsonObject> events=new LinkedHashMap<>(),drives=new LinkedHashMap<>(),requested=new LinkedHashMap<>();
    private final Map<Integer,JsonObject> receipts=new HashMap<>(),driveByIndex=new HashMap<>();
    private final Map<Integer,Integer> executionByIndex=new HashMap<>();
    private final Set<Integer> ambiguousIndex=new HashSet<>(),ambiguousReceipt=new HashSet<>();
    private final Set<Integer> ambiguous=new HashSet<>();
    private final Map<Integer,List<JsonObject>> transitions=new HashMap<>();
    private final IdentityHashMap<JsonObject,Integer> references=new IdentityHashMap<>();
    private final NavigableMap<Long,JsonObject> results=new TreeMap<>();
    private final Map<String,JsonObject> previous=new HashMap<>();
    private final Map<String,JsonObject> previousOutput=new HashMap<>();
    private final Map<String,Blueprint.Port> ports=new HashMap<>();
    private final Set<String> outputPins,inputPins;
    private long firstGap=Long.MAX_VALUE;
    private String prefixGap;
    private ComparisonModel candidate,frozen;

    ComparisonTrial(ComparisonView view,int index,JsonObject raw) {
        this.view=view;
        this.index=index;
        this.id=view.spec.trials().get(index).id();
        this.raw=raw;
        for(var p:view.bp.ports())ports.put(p.name(),p);
        outputPins=object(view.candidate,"outputBits").keySet();
        inputPins=new LinkedHashSet<>();
        for(var e:array(view.candidate,"inputs"))inputPins.add(e.getAsString());
        inputPins.remove(view.clock);
    }
    JsonObject row(String kind,int gt) {
        var row=obj("kind",kind,"trial",id,"trialIndex",index,"gt",gt);
        view.rows.add(row);
        return row;
    }
    void link(JsonObject to,String kind,JsonObject source) {
        if(source==null)return;
        int ref=references.computeIfAbsent(source,k->{
            int n=view.facts.size();
            view.facts.add(new EvidenceView.Fact(index,id,kind,k));
            return n;
        });
        to.addProperty("_comparisonIndex",ref);
    }
    private JsonObject eventRef(JsonObject event) {
        var result=fields(event,"gt","phase","stage","seq","actionSeq","actionIndex","part","world","dimension","port","before","after");
        link(result,"events",event);
        return result;
    }
    private static long time(int gt,String phase) { return 2L*gt+("pre".equals(phase)||"tick".equals(phase)?0:1); }
    private static long time(JsonObject where) {
        return time(number(where,"gt"),TrialArchive.samplePhase(where,string(where,"phase")));
    }
    private static String samples(String stage) { return "setup".equals(stage)?"setupSamples":"samples"; }
    JsonObject sample(String stage,int gt,String phase) {
        var samples=array(raw,samples(stage));
        long key=time(gt,phase);
        int lo=0,hi=samples.size();
        while(lo<hi) {
            int mid=(lo+hi)>>>1;
            var s=samples.get(mid).getAsJsonObject();
            if(time(s)<key)lo=mid+1;
            else hi=mid;
        }
        if(lo>=samples.size())return null;
        var found=samples.get(lo).getAsJsonObject();
        if(number(found,"gt")!=gt||!phase.equals(string(found,"phase"))||
                lo+1<samples.size()&&time(samples.get(lo+1).getAsJsonObject())==key)return null;
        return found;
    }
    private boolean location(JsonObject e,boolean driver) {
        var port=ports.get(string(e,"port"));
        if(port==null||!port.part().equals(string(e,"part"))||
                !view.installation.dimension(port.part()).equals(string(e,"dimension")))return false;
        return Json.GSON.toJsonTree(view.installation.world(port.part(),driver?port.outside():port.pos())).equals(e.get("world"));
    }
    private List<JsonObject> preview(String section) {
        var out=new ArrayList<JsonObject>();
        for(var item:array(view.preview,section)) {
            var r=item.getAsJsonObject();
            if(number(r,"trialIndex")==index&&id.equals(string(r,"trial")))out.add(r);
        }
        return out;
    }
    private JsonObject missing(String reason,long at) {
        if(at<firstGap) {
            firstGap=at;
            prefixGap=reason;
        }
        var gap=view.gap(index,id,reason);
        if(at!=Long.MIN_VALUE)gap.addProperty("gt",Math.floorDiv(at,2));
        return gap;
    }
    void timingEvidence(JsonObject row) {
        var at=object(object(row,"finding"),"edge");
        attachBoundary(row,at,"observedEdge");
    }
    void receiverEvidence(JsonObject row,JsonObject at) {
        attachBoundary(row,at,"edge");
        if(!row.has("edge")||!row.has("_comparisonIndex"))status(row,false,"MISSING_RECEIVER_OBSERVATION");
        else row.addProperty("status","OBSERVED");
    }
    private void attachBoundary(JsonObject row,JsonObject at,String name) {
        var rawEvents=array(raw,"events");
        int seq=number(at,"seq");
        if(seq>0&&seq<=rawEvents.size()) {
            var event=rawEvents.get(seq-1).getAsJsonObject();
            if(number(event,"seq")==seq&&time(at)==time(event)&&
                    Objects.equals(at.get("nativePhase"),event.get("phase"))&&
                    Objects.equals(at.get("world"),event.get("world"))&&
                    Objects.equals(at.get("dimension"),event.get("dimension"))&&
                    Objects.equals(at.get("part"),event.get("part")))row.add(name,eventRef(event));
        }
        if(row.has("gt")&&row.has("phase"))
            link(row,"samples",sample("timeline",number(row,"gt"),string(row,"phase")));
    }
    private void readEvents() {
        var coverage=one(array(view.report,"sampleCoverage"),r->id.equals(string(r,"trial")));
        int prior=0;
        long last=Long.MIN_VALUE;
        JsonObject previousEvent=null;
        for(var item:array(raw,"events")) {
            var event=item.getAsJsonObject();
            int seq=number(event,"seq"),action=number(event,"actionSeq");
            boolean setup="setup".equals(string(event,"stage"));
            if(seq!=prior+1||!setup&&time(event)<last) {
                var gap=missing("MISSING_EVENT_PREFIX",last);
                if(previousEvent!=null)gap.add("before",eventRef(previousEvent));
                gap.add("after",eventRef(event));
                if(seq>prior+1)gap.add("missingSeq",obj("from",prior+1,"through",seq-1));
            }
            prior=seq;
            previousEvent=event;
            if(!setup)last=time(event);
            events.put(seq,event);
            if("drive".equals(string(event,"kind"))) {
                if(drives.put(action,event)!=null)ambiguous.add(action);
            } else if("power".equals(string(event,"kind"))) {
                transitions.computeIfAbsent(action,k->new ArrayList<>()).add(event);
            }
        }
        if(events.size()!=number(object(view.observed,"eventCounts"),id)||!yes(coverage,"eventStreamComplete"))
            missing("UNCONFIRMED_EVENT_COVERAGE",firstGap==Long.MAX_VALUE?Long.MIN_VALUE:firstGap);
        if(!yes(raw,"complete")||coverage!=null&&!yes(coverage,"complete")) {
            long next=-2L*view.spec.trials().get(index).warmup();
            for(var item:array(raw,"samples")) {
                if(time(item.getAsJsonObject())!=next)break;
                next++;
            }
            missing("INCOMPLETE_SAMPLES",next);
        }
    }
    /** Public requests and readbacks remain comparable even without a single root reference model. */
    void compareDriveFacts() {
        readEvents();
        var requests=new ArrayList<JsonObject>();
        var actions=view.spec.trials().get(index).actions();
        for(int i=0;i<actions.size();i++) {
            var a=actions.get(i);
            if(!"drive".equals(a.kind())||a.data().has("slot")||a.data().has("when")||!a.data().has("value"))break;
            int strength=number(a.data(),"value");
            String stage=a.source()==null?(a.gt()<0?"setup":"timeline"):a.source().reason();
            requests.add(obj("source",a.source(),"stage",stage,"port",a.port(),"phase","action","actionIndex",i,
                    "requestedGt",a.gt(),"strength",strength,"value",strength>0));
        }
        compareDrives(requests);
    }
    void compare() {
        readEvents();
        for(var r:preview("stops"))view.gap(index,id,"REQUEST_SEQUENCE_STOPPED").add("stop",r);
        for(var r:preview("clockGaps"))view.gap(index,id,"UNCERTAIN_REQUEST_CLOCK").add("request",r);
        candidate=new ComparisonModel(this,view.candidateTiming,"candidate");
        if(view.frozenTiming!=null)frozen=new ComparisonModel(this,view.frozenTiming,"frozen");
        compareDrives(preview("drives"));
        var checks=preview("checkpoints");
        for(var check:checks)if("setup".equals(string(check,"stage")))checkpoint(check);
        compareEdges();
        for(var check:checks)if(!"setup".equals(string(check,"stage")))checkpoint(check);
    }
    private static void status(JsonObject row,boolean different,String gap) {
        row.addProperty("status",different?"DIFFERENT":gap==null?"MATCH":"UNRESOLVED");
        if(gap!=null)row.addProperty("gap",gap);
    }
    private void compareDrives(List<JsonObject> requests) {
        int prior=0;
        var matched=new HashSet<Integer>();
        boolean historical=view.plan.isEmpty();
        for(var e:array(raw,"driveReadbacks")) {
            var receipt=e.getAsJsonObject();
            int seq=number(receipt,"requestSeq");
            if(receipts.put(seq,receipt)!=null)ambiguousReceipt.add(seq);
        }
        for(var event:drives.values()) {
            int sequence=number(event,"actionSeq");
            int action=historical&&sequence>0?sequence-1:number(event,"actionIndex");
            if(action>=0&&driveByIndex.put(action,event)!=null)ambiguousIndex.add(action);
        }
        for(var request:requests) {
            int action=number(request,"actionIndex"),gt=number(request,"requestedGt"),wanted=number(request,"strength");
            String port=string(request,"port"),stage=string(request,"stage");
            var row=row("drive",gt);
            row.add("request",fields(request,"source","stage","port","phase","actionIndex","requestedGt","strength","value"));
            row.addProperty("actionIndex",action);
            row.addProperty("port",port);
            row.addProperty("stage",stage);
            var event=driveByIndex.get(action);
            int seq=number(event,"seq"),execution=number(event,"actionSeq");
            var receipt=receipts.get(seq);
            boolean paired=event!=null&&receipt!=null&&!ambiguous.contains(execution)&&!ambiguousIndex.contains(action)&&
                    !ambiguousReceipt.contains(seq)&&port.equals(string(receipt,"requestedPort"))&&
                    Objects.equals(event.get("port"),receipt.get("port"))&&execution==number(receipt,"actionSeq")&&
                    Objects.equals(event.get("world"),receipt.get("driverWorld"))&&location(event,true)&&
                    Objects.equals(receipt.get("source"),request.get("source"))&&
                    (historical||action==number(receipt,"actionIndex"));
            row.addProperty("paired",paired);
            if(!paired) {
                row.add("unpaired",obj("actionIndex",action,"requestedGt",gt));
                status(row,false,event==null||receipt==null?"NO_DRIVE_RECEIPT":"AMBIGUOUS_DRIVE_RECEIPT");
                continue;
            }
            matched.add(execution);
            executionByIndex.put(action,execution);
            row.addProperty("binding",historical?"FIXED_SEQUENCE_AND_SOURCE":"RECORDED_ACTION_INDEX");
            var readback=fields(receipt,"order","actionIndex","requestSeq","actionSeq","requestedPort","port","gt",
                    "effectiveGt","driver","contact","status","contactWorld");
            link(readback,"driveReadbacks",receipt);
            row.add("readback",readback);
            row.add("server",eventRef(event));
            int actual=number(event,"gt");
            String actualStage=string(event,"stage");
            var post=sample(actualStage,actual,"post");
            link(row,samples(actualStage),post);
            var driver=object(post,"drivers");
            var contact=object(post,"contacts");
            var values=object(post,"values");
            row.add("driver",driver.get(port));
            row.add("contact",contact.get(port));
            row.add("sample",values.get(port));
            var power=new JsonArray();
            boolean ordered=number(event,"seq")>prior;
            prior=number(event,"seq");
            for(var change:transitions.getOrDefault(execution,List.of()))if(Objects.equals(event.get("port"),change.get("port"))&&location(change,false)) {
                power.add(eventRef(change));
                ordered&=number(change,"seq")>prior;
            }
            row.add("transitions",power);
            String gap=level(driver,port)==null||level(contact,port)==null||level(values,port)==null?"MISSING_PORT_SAMPLE":null;
            if(gap==null)row.addProperty("arrivalMatches",level(contact,port)==(wanted>0)&&level(values,port)==(wanted>0));
            boolean wrongTarget=!port.equals(string(event,"port"));
            boolean different=wrongTarget||actual!=gt||number(event,"after")!=wanted||!"action".equals(string(event,"phase"))||
                    !stage.equals(actualStage)||!ordered;
            if(different)row.addProperty("difference",wrongTarget?"SERVER_TARGET":"SERVER_ACTION");
            else if(gap==null&&number(driver,port)!=wanted) {
                different=true;
                row.addProperty("difference","CONTROL_DRIVER");
            } else if(gap==null&&(level(contact,port)!=(wanted>0)||level(values,port)!=(wanted>0))) {
                different=true;
                row.addProperty("difference","PORT_ARRIVAL");
            }
            if(power.isEmpty()&&gap==null&&!different&&Boolean.valueOf(wanted==0).equals(level(object(event,"beforeValues"),port))) {
                gap="MISSING_PORT_TRANSITION";
                if(time(event)<firstGap) {
                    firstGap=time(event);
                    prefixGap=gap;
                }
            }
            status(row,different,gap);
        }
        for(var e:drives.entrySet())if(!matched.contains(e.getKey())) {
            var row=row("drive",number(e.getValue(),"gt"));
            row.add("server",eventRef(e.getValue()));
            row.addProperty("paired",false);
            status(row,false,"UNPAIRED_SERVER_ACTION");
        }
    }
    private void compareEdges() {
        var requests=preview("edges");
        for(var e:requests) {
            var action=executionByIndex.get(number(e,"actionIndex"));
            if(action!=null)requested.put(action,e);
        }
        var pairedActions=new HashSet<Integer>();
        int receivedIndex=0;
        for(var e:events.values()) {
            if(!"power".equals(string(e,"kind"))||!view.clock.equals(string(e,"port"))||
                    number(e,"before")!=0||number(e,"after")<=0)continue;
            if("setup".equals(string(e,"stage"))&&number(e,"gt")>=0)continue;
            int seq=number(e,"seq"),gt=number(e,"gt"),action=number(e,"actionSeq");
            var cycle=candidate.cycle(seq);
            var edge=object(cycle,"edge");
            var valid=object(cycle,"validFrom");
            var request=requested.get(action);
            boolean paired=request!=null&&!ambiguous.contains(action)&&drives.containsKey(action)&&
                    (view.plan.isEmpty()||Objects.equals(request.get("actionIndex"),e.get("actionIndex")))&&
                    view.clock.equals(string(drives.get(action),"port"))&&location(drives.get(action),true)&&location(e,false)&&
                    number(drives.get(action),"seq")<seq&&transitions.getOrDefault(action,List.of()).stream()
                    .filter(p->view.clock.equals(string(p,"port"))&&number(p,"before")==0&&number(p,"after")>0).count()==1;
            var row=row("edge",gt);
            row.add("edge",eventRef(e));
            row.add("boundary",fields(edge,"gt","phase"));
            row.addProperty("receivedEdgeIndex",receivedIndex++);
            row.addProperty("paired",paired);
            if(paired) {
                pairedActions.add(action);
                row.add("edgeIndex",request.get("edgeIndex"));
                row.add("actionIndex",request.get("actionIndex"));
                row.add("requestedGt",request.get("requestedGt"));
                row.add("requestedInputs",request.get("inputs"));
                row.add("ideal",request.get("outputs"));
            }
            row.add("window",fields(cycle,"setupFrom","holdThrough","validFrom","untilExclusive","observeThrough","periodThrough"));
            if(frozen!=null)row.add("frozenWindow",fields(frozen.cycle(seq),"setupFrom","holdThrough","validFrom","untilExclusive","observeThrough","periodThrough"));
            var bits=new LinkedHashMap<String,Boolean>();
            var at=sample(string(e,"stage"),gt,string(edge,"phase"));
            for(String pin:inputPins) {
                var actual=level(object(e,"beforeValues"),pin);
                var contact=level(object(at,"contacts"),pin);
                var value=level(object(at,"values"),pin);
                bits.put(pin,actual!=null&&actual.equals(contact)&&actual.equals(value)?actual:null);
            }
            row.add("receivedInputs",view.words(bits));
            if(at!=null) {
                var sampleAt=fields(at,"gt","phase");
                link(sampleAt,samples(string(e,"stage")),at);
                row.add("inputSample",sampleAt);
            }
            if(!location(e,false)||cycle==null||time(edge)>=firstGap) {
                String reason=time(edge)>=firstGap?prefixGap:"UNCONFIRMED_CLOCK_EDGE";
                candidate.halt(reason);
                if(frozen!=null)frozen.halt(reason);
            }
            var actualCandidate=candidate.rise(e,bits);
            var actualFrozen=frozen==null?null:frozen.rise(e,bits);
            if(actualCandidate!=null)row.add("candidateOnReceived",view.words(actualCandidate));
            if(actualFrozen!=null)row.add("frozenOnReceived",view.words(actualFrozen));
            if(candidate.stop()!=null)row.addProperty("candidateStop",candidate.stop());
            if(frozen!=null&&frozen.stop()!=null)row.addProperty("frozenStop",frozen.stop());
            var sample=sample("timeline",number(valid,"gt"),string(valid,"phase"));
            var observed=observed(sample,outputPins);
            row.add("observed",view.words(observed));
            if(sample!=null) {
                row.add("outputSample",fields(sample,"gt","phase"));
                link(row,"samples",sample);
            }
            boolean complete=!observed.containsValue(null)&&!observed.isEmpty();
            if(complete&&actualCandidate!=null)row.addProperty("candidateMatches",actualCandidate.equals(observed));
            if(complete&&actualFrozen!=null&&Objects.equals(valid,object(frozen.cycle(seq),"validFrom")))
                row.addProperty("frozenMatches",actualFrozen.equals(observed));
            if(paired&&complete&&!request.has("unknown"))row.addProperty("requestMatches",row.get("ideal").equals(row.get("observed")));
            boolean changed=false;
            if(paired) {
                if(edge.has("gt")&&edge.has("phase")) {
                    changed=time(number(request,"requestedGt"),string(request,"phase"))!=time(edge);
                    row.addProperty("edgeOnTime",!changed);
                }
                var changedPins=new JsonArray();
                for(String pin:inputPins)if(bits.get(pin)!=null&&object(request,"inputBits").has(pin)&&
                        !object(request,"inputBits").get(pin).isJsonNull()&&
                        !new JsonPrimitive(bits.get(pin)).equals(object(request,"inputBits").get(pin)))changedPins.add(pin);
                changed|=!changedPins.isEmpty();
                row.add("changedInputs",changedPins);
            }
            boolean mismatch=disagrees(row);
            if(complete&&actualCandidate!=null)outputDifferences(row,observed,valid);
            String gap=!paired?"UNPAIRED_RECEIVED_EDGE":candidate.stop()!=null?candidate.stop():
                    frozen!=null&&frozen.stop()!=null?frozen.stop():!complete?"MISSING_OUTPUT_SAMPLE":null;
            if(mismatch&&!changed) {
                row.addProperty("gt",number(valid,"gt"));
                row.add("phase",valid.get("phase"));
            }
            status(row,changed||mismatch,gap);
            if(!edge.isEmpty())results.put(time(edge),row);
        }
        for(var e:requests)if(!pairedActions.contains(executionByIndex.get(number(e,"actionIndex")))) {
            var row=row("edge",number(e,"requestedGt"));
            row.add("unpaired",fields(e,"requestedGt","phase","actionIndex","edgeIndex","stage"));
            row.addProperty("paired",false);
            status(row,false,"UNPAIRED_REQUEST_EDGE");
        }
    }
    private void outputDifferences(JsonObject edge,Map<String,Boolean> observed,JsonObject valid) {
        var changes=new JsonArray();
        for(var field:object(edge,"observed").entrySet()) {
            String port=field.getKey();
            var word=fields(edge,"_comparisonIndex");
            word.addProperty("port",port);
            word.add("gt",valid.get("gt"));
            word.add("phase",valid.get("phase"));
            word.add("observed",field.getValue());
            boolean different=false;
            for(String key:List.of("candidateOnReceived","frozenOnReceived")) {
                if(key.equals("frozenOnReceived")&&!edge.has("frozenMatches"))continue;
                var value=object(edge,key).get(port);
                if(value==null||value.isJsonNull())continue;
                word.add(key,value);
                different|=!value.equals(field.getValue());
            }
            if(!different) {
                previousOutput.put(port,word);
                continue;
            }
            var last=previousOutput.get(port);
            if(last!=null)word.add("previousMatch",last);
            word.add("interval",obj("fromExclusive",last==null?null:last.get("gt"),"toInclusive",valid.get("gt")));
            var bits=new LinkedHashMap<String,Boolean>();
            observed.forEach((pin,level)->{ if(port.equals(group(pin)))bits.put(pin,level); });
            word.add("influence",influence(word,bits));
            changes.add(word);
        }
        if(!changes.isEmpty())edge.add("differences",changes);
    }
    private static boolean disagrees(JsonObject r) {
        return r.has("candidateMatches")&&!yes(r,"candidateMatches")||r.has("frozenMatches")&&!yes(r,"frozenMatches")||
                r.has("requestMatches")&&!yes(r,"requestMatches");
    }
    private static Map<String,Boolean> observed(JsonObject sample,Collection<String> pins) {
        var bits=new LinkedHashMap<String,Boolean>();
        for(String name:pins)bits.put(name,level(object(sample,"values"),name));
        return bits;
    }
    private static boolean within(long time,JsonObject window) {
        return window.has("validFrom")&&time>=time(object(window,"validFrom"))&&
                (!window.has("untilExclusive")||time<time(object(window,"untilExclusive")));
    }
    private static void compareValue(JsonObject row,String key,JsonElement reference,JsonElement value) {
        if(reference==null||reference.isJsonNull()||value.isJsonNull())return;
        row.add(key,reference);
        row.addProperty(key.startsWith("candidate")?"candidateMatches":"frozenMatches",value.equals(reference));
    }
    private void checkpoint(JsonObject request) {
        int gt=number(request,"requestedGt");
        String stage=string(request,"stage"),phase=string(request,"phase");
        String port=string(request,"object");
        if(port.startsWith("dut."))port=port.substring(4);
        var row=row("checkpoint",gt);
        row.addProperty("port",port);
        for(String k:List.of("planCheckIndex","stage","phase","mode","source","edgeIndex","expected","ideal","operator","requestedGt"))
            if(request.has(k))row.add(k,request.get(k));
        row.add("logicStatus",request.get("status"));
        boolean metric="report".equals(string(request,"mode"));
        var nativeCheck=one(array(view.report,metric?"metrics":"checks"),r->id.equals(string(r,"trial"))&&gt==number(r,"gt")&&
                stage.equals(string(r,"stage"))&&phase.equals(string(r,"phase"))&&
                Objects.equals(request.get("mode"),r.get("mode"))&&Objects.equals(request.get("source"),r.get("source")));
        var pins=new LinkedHashSet<String>();
        for(String pin:outputPins)if(port.equals(group(pin))||port.equals(pin))pins.add(pin);
        var reportPins=new LinkedHashSet<String>();
        for(var pin:array(nativeCheck,"ports"))reportPins.add(pin.getAsString());
        boolean paired=nativeCheck!=null&&!pins.isEmpty()&&pins.equals(reportPins)&&number(nativeCheck,"evaluatedGt")==gt;
        row.addProperty("paired",paired);
        if(nativeCheck!=null&&nativeCheck.has("status"))row.add("nativeStatus",nativeCheck.get("status"));
        if(!paired) {
            status(row,false,"UNBOUND_CHECKPOINT");
            return;
        }
        var post=sample(stage,gt,phase);
        link(row,samples(stage),post);
        var bits=observed(post,pins);
        var value=view.word(bits,port);
        row.add("observed",value);
        if(metric&&nativeCheck.has("value")) {
            var recorded=nativeCheck.get("value");
            row.add("nativeMetric",recorded);
            if(recorded.isJsonObject())recorded=recorded.getAsJsonObject().get("value");
            if(recorded!=null&&recorded.isJsonPrimitive()&&!value.isJsonNull())
                row.addProperty("metricMatches",recorded.equals(value));
        }
        if(!value.isJsonNull()&&row.has("ideal")&&!row.get("ideal").isJsonNull())
            row.addProperty("requestMatches",value.equals(row.get("ideal")));
        long boundary=time(gt,phase);
        var prior=results.floorEntry(boundary);
        var result=prior==null?null:prior.getValue();
        if("setup".equals(stage)&&gt==0&&firstGap>0) {
            var initial=candidate.atStart(post);
            var original=frozen==null?null:frozen.atStart(post);
            if(initial!=null)compareValue(row,"candidateOnReceived",initial.get(port),value);
            if(original!=null)compareValue(row,"frozenOnReceived",original.get(port),value);
        } else if(result!=null) {
            row.add("edge",result.get("edge"));
            row.add("receivedEdgeIndex",result.get("receivedEdgeIndex"));
            if(boundary<firstGap&&within(boundary,object(result,"window")))
                compareValue(row,"candidateOnReceived",object(result,"candidateOnReceived").get(port),value);
            if(boundary<firstGap&&within(boundary,object(result,"frozenWindow")))
                compareValue(row,"frozenOnReceived",object(result,"frozenOnReceived").get(port),value);
        }
        boolean mismatch=disagrees(row)||"FAIL".equals(string(nativeCheck,"status"))||
                row.has("metricMatches")&&!yes(row,"metricMatches");
        String gap=value.isJsonNull()?"MISSING_OUTPUT_BITS":!row.has("candidateOnReceived")?"NO_LEGAL_REFERENCE":
                metric&&!row.has("metricMatches")?"MISSING_RECORDED_VALUE":
                !row.has("ideal")||row.get("ideal").isJsonNull()?"NO_REQUEST_REFERENCE":null;
        status(row,mismatch,gap);
        if(mismatch) {
            var previousMatch=previous.get(port);
            if(previousMatch!=null)row.add("previousMatch",previousMatch);
            row.add("interval",obj("fromExclusive",previousMatch==null?null:previousMatch.get("gt"),"toInclusive",gt));
            row.add("influence",influence(row,bits));
        } else if(gap==null)previous.put(port,fields(row,"gt","phase","port","planCheckIndex","observed","_comparisonIndex"));
    }
    private JsonArray influence(JsonObject row,Map<String,Boolean> bits) {
        var result=new JsonArray();
        var logic=object(view.bp.metadata(),"logic");
        for(var bit:bits.entrySet()) {
            String pin=bit.getKey();
            int lane=pin.contains("[")?Integer.parseInt(pin.substring(pin.lastIndexOf('[')+1,pin.length()-1)):0;
            var differs=new JsonArray();
            for(String name:List.of("candidateOnReceived","frozenOnReceived","expected","ideal")) {
                if(!row.has(name)||!row.get(name).isJsonPrimitive()||bit.getValue()==null)continue;
                var wanted=row.getAsJsonPrimitive(name);
                boolean high=wanted.isBoolean()?wanted.getAsBoolean():wanted.getAsBigInteger().testBit(lane);
                if(high!=bit.getValue())differs.add(name);
            }
            if(differs.isEmpty())continue;
            int gate=number(object(view.candidate,"outputBits"),pin);
            var node=one(array(logic,"nodes"),n->gate==number(n,"id"));
            var reg=one(array(logic,"registers"),r->gate==number(r,"old"));
            var path=obj("pin",pin,"lane",lane,"observed",bit.getValue(),"differsFrom",differs,
                    "basis","STATIC_DEPENDENCY","gate",gate,"node",fields(node,"name","op","in","source"));
            if(reg!=null)path.add("register",fields(reg,"next","storage","source"));
            var p=ports.get(pin);
            if(p!=null)path.add("terminal",obj("part",p.part(),"local",p.pos(),"world",view.installation.world(p.part(),p.pos()),
                    "dimension",view.installation.dimension(p.part())));
            result.add(path);
        }
        return result;
    }
}
