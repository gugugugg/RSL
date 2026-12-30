package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.Json;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;
import static dev.rsl.tools.FlowView.*;

/** Observed legs only. The verified ledger remains authoritative for first-delivery counts. */
final class FlowTrail {
    private final FlowView view;
    private final JsonObject row;
    private final Set<String> targets,batches,missing;
    private final String item;
    private final int deadline;
    private record Holder(String name,String instance,String dimension,String item,String components) {}
    private static final class Origin {
        final JsonObject record;
        final String batch;
        JsonObject last;
        boolean possible,atTarget;
        Origin(JsonObject event) {
            record=last=event;
            batch=str(event,"batch","");
        }
    }
    // Bounds for a batch in one holder are marginal. They must never be added
    // across holders to answer a joint delivery question.
    private record Share(int low,int high,JsonObject earliest,JsonObject latest) {
        Share plus(Share other) {
            return new Share(low+other.low,high+other.high,earliest,other.latest);
        }
    }
    private static final class Stock {
        int size;
        JsonObject changed;
        final Map<Origin,Share> amounts=new LinkedHashMap<>();
    }
    private record Leg(JsonObject event,Map<Origin,Share> cargo,boolean paired) {}
    private final Map<Holder,Stock> stock=new LinkedHashMap<>();
    private final List<Origin> origins=new ArrayList<>();
    private final List<Leg> legs=new ArrayList<>();
    private final List<JsonObject> gaps=new ArrayList<>();
    private record Device(String name,String instance,String dimension) {}
    private final Set<Device> devices=new HashSet<>();
    private final Set<Origin> chosen=new LinkedHashSet<>();
    private final Map<String,JsonObject> steps=new HashMap<>();
    FlowTrail(FlowView view,JsonObject row,Set<String> targets,Set<String> batches,String item,Set<String> missing) {
        this.view=view;
        this.row=row;
        this.targets=targets;
        this.batches=batches;
        this.item=item;
        this.missing=missing;
        deadline=number(row,"deadlineGt",0);
    }
    void describe(JsonObject observed,JsonObject history,JsonArray detail,int seq) {
        for(var v:array(history,"gaps")) {
            var gap=v.getAsJsonObject();
            if(through(gap,seq))gaps.add(gap);
        }
        for(var v:array(history,"events")) {
            var event=v.getAsJsonObject();
            if(!through(event,seq))continue;
            if(event.has("operation") && event.has("step")) {
                String key=event.get("operation")+"/"+event.get("step");
                var previous=steps.putIfAbsent(key,event);
                if(previous!=null) {
                    if(!withoutSeq(event).equals(withoutSeq(previous)))missing.add("INCONSISTENT_OPERATION");
                    continue;
                }
            }
            move(event);
        }
        boolean aggregate="quantity".equals(str(row,"measure",""));
        var available=new LinkedHashSet<String>();
        for(var origin:origins) {
            boolean initial="initial".equals(str(origin.record,"kind",""));
            boolean relevant=item.isEmpty() || item.equals(str(origin.record,"item","")) || origin.atTarget;
            if(aggregate) {
                if(!relevant || (initial && !origin.atTarget))continue;
            } else if(!batches.contains(origin.batch) && !(batches.contains("*") && !initial && relevant))continue;
            if(yes(row,"dropOnly",false) && (!"drop".equals(str(origin.record,"kind","")) ||
                    number(origin.record,"seq",-1)<=number(row,"cursorSeq",-1)))continue;
            chosen.add(origin);
            if(!origin.batch.isEmpty())available.add(origin.batch);
        }
        if(!aggregate && !batches.contains("*") && !available.containsAll(batches))missing.add("BATCH_ORIGIN_MISSING");
        row.add("batches",Json.GSON.toJsonTree(available));
        row.addProperty("batchCount",available.size());
        row.addProperty("originCount",chosen.size());
        if(!aggregate)row.add("requestedBatches",Json.GSON.toJsonTree(batches));
        if(item.isEmpty() && !chosen.isEmpty()) {
            var items=new LinkedHashSet<String>();
            for(var o:chosen)items.add(str(o.record,"item",""));
            row.add("originItems",Json.GSON.toJsonTree(items));
        }
        for(var origin:chosen)batch(observed,origin,detail,aggregate);
        int transfers=0;
        for(var leg:legs) {
            if(Collections.disjoint(leg.cargo.keySet(),chosen) && !unassignedLeg(leg))continue;
            detail.add(transfer(leg,aggregate));
            transfers++;
        }
        row.addProperty("transferCount",transfers);
        if(transfers==0 && chosen.isEmpty())row.addProperty("emptyReason","NO_MATCHING_MOVEMENT");
        if(transfers>0 && !history.has("operations"))missing.add("NO_OPERATION_READBACK");
        waits(history,detail,seq);
        for(var gap:gaps) {
            var proof=view.ref("history.gaps",gap);
            proof.addProperty("kind","GAP");
            proof.addProperty("scope","TRIAL");
            copy(proof,gap,"gt","phase","seq","reason","detail");
            detail.add(proof);
        }
        if(!gaps.isEmpty()) {
            row.addProperty("trialGapsAtCut",gaps.size());
            row.addProperty("gapScope","TRIAL_NOT_CAUSAL");
        }
        if(row.has("inventory")) {
            var end=object(row,"inventory").deepCopy();
            end.addProperty("kind","INVENTORY");
            detail.add(end);
        }
    }
    private boolean through(JsonObject event,int seq) {
        int gt=number(event,"gt",Integer.MIN_VALUE);
        if(gt==Integer.MIN_VALUE || !event.has("seq")) {
            missing.add("EVENT_ORDER_NOT_RECORDED");
            return false;
        }
        // With no post boundary the relative order of records at the cut is unknown.
        return gt<deadline || gt==deadline && seq!=Integer.MAX_VALUE && number(event,"seq",0)<=seq;
    }
    private static JsonObject withoutSeq(JsonObject event) {
        var result=event.deepCopy();
        result.remove("seq");
        return result;
    }
    private static String base(String holder) {
        int slot=holder.lastIndexOf('#');
        return slot>0?holder.substring(0,slot):holder;
    }
    private boolean target(String holder) {
        return targets.contains(holder) || targets.contains(base(holder));
    }
    // A missing opening balance breaks attribution, not the recorded movement
    // itself. Keep the actual edge separate from a selected batch's route.
    private boolean unassignedLeg(Leg leg) {
        if(leg.paired)return false;
        var event=leg.event;
        for(var origin:chosen)if(origin.record==event)return true;
        return target(str(event,"from","")) && (item.isEmpty() || item.equals(str(event,"item","")))
                || target(str(event,"to","")) && (item.isEmpty() || item.equals(str(event,"outputItem",str(event,"item",""))));
    }
    private Holder holder(JsonObject e,String side) {
        boolean converted=side.equals("to") && "convert".equals(str(e,"kind",""));
        String key=converted?"outputComponents":"components";
        String components=e.has(key)?e.get(key).toString():"";
        var h=new Holder(str(e,side,""),str(e,side+"Instance",""),str(e,side+"Dimension",str(e,"dimension","")),
                str(e,converted?"outputItem":"item",""),components);
        // Some old removals have no component field. Do not resolve multiple candidates by file order.
        if(side.equals("from") && components.isEmpty()) {
            Holder found=null;
            for(var k:stock.keySet())if(h.name.equals(k.name) && h.instance.equals(k.instance) &&
                    h.dimension.equals(k.dimension) && h.item.equals(k.item)) {
                if(found!=null)return h;
                found=k;
            }
            if(found!=null)return found;
        }
        return h;
    }
    private void move(JsonObject event) {
        int count=number(event,"count",0);
        if(count<=0 || !event.has("item") || !event.has("to") && !event.has("from"))return;
        int output=number(event,"outCount",count);
        var cargo=new LinkedHashMap<Origin,Share>();
        boolean paired=false;
        if(event.has("from")) {
            var from=holder(event,"from");
            var source=stock.get(from);
            if(source!=null && source.size>=count && number(event,"fromBefore",source.size)==source.size &&
                    number(event,"fromAfter",source.size-count)==source.size-count &&
                    number(event,"accepted",count)==count) {
                int left=source.size-count;
                for(var it=source.amounts.entrySet().iterator();it.hasNext();) {
                    var entry=it.next();
                    var amount=entry.getValue();
                    int low=Math.max(0,amount.low-left),high=Math.min(count,amount.high);
                    if(high>0) {
                        var origin=entry.getKey();
                        origin.last=event;
                        if(low!=high)origin.possible=true;
                        cargo.put(origin,new Share(low,high,amount.earliest,amount.latest));
                    }
                    if(left==0)it.remove();
                    else entry.setValue(new Share(Math.max(0,amount.low-count),Math.min(left,amount.high),
                            amount.earliest,amount.latest));
                }
                source.size=left;
                source.changed=event;
                if(left==0)stock.remove(from);
                paired=true;
            } else {
                if(source!=null) {
                    for(var origin:source.amounts.keySet())origin.possible=true;
                    stock.remove(from);
                }
                if(item.isEmpty() || item.equals(from.item))missing.add("SOURCE_BALANCE_UNRESOLVED");
            }
            legs.add(new Leg(event,cargo,paired));
        }
        if(!event.has("to") || output<=0)return;
        var to=holder(event,"to");
        boolean convert="convert".equals(str(event,"kind",""));
        if(cargo.isEmpty() || convert && (!"inherit".equals(str(event,"mapping","")) || output!=count)) {
            var origin=new Origin(event);
            origin.possible=event.has("from") || "create".equals(str(event,"kind","")) ||
                    yes(event,"originUnknown",false) || event.has("candidateBatches");
            origins.add(origin);
            cargo=new LinkedHashMap<>();
            cargo.put(origin,new Share(output,output,event,event));
        }
        var dest=stock.computeIfAbsent(to,k->new Stock());
        if(number(event,"toBefore",dest.size)!=dest.size || number(event,"toAfter",dest.size+output)!=dest.size+output) {
            for(var origin:dest.amounts.keySet())origin.possible=true;
            for(var origin:cargo.keySet())origin.possible=true;
            if(item.isEmpty() || item.equals(to.item))missing.add("DESTINATION_BALANCE_UNRESOLVED");
        }
        for(var entry:cargo.entrySet()) {
            if(target(to.name) && (item.isEmpty() || item.equals(to.item)))entry.getKey().atTarget=true;
            var amount=entry.getValue();
            dest.amounts.merge(entry.getKey(),new Share(amount.low,amount.high,event,event),Share::plus);
        }
        dest.size+=output;
        dest.changed=event;
    }
    private JsonObject eventRef(JsonObject event) {
        var ref=view.ref("history.events",event);
        copy(ref,event,"gt","phase","seq");
        return ref;
    }
    private static void identity(JsonObject obj,Origin origin) {
        if(!origin.batch.isEmpty())obj.addProperty("batch",origin.batch);
        obj.add("originSeq",origin.record.get("seq"));
    }
    private void batch(JsonObject observed,Origin origin,JsonArray detail,boolean aggregate) {
        var first=origin.record;
        var summary=eventRef(first);
        identity(summary,origin);
        summary.addProperty("kind","BATCH");
        summary.add("originKind",first.get("kind"));
        copy(summary,first,"item","components","count","to","toInstance","toWorld","dimension","actor","operation","step");
        if(first.has("to"))device(first,"to");
        String scope=!aggregate?"REQUESTED_BATCH":origin.atTarget?"TARGET_HISTORY":"SAME_ITEM_ONLY";
        summary.addProperty("scope",scope);
        if(origin.possible) {
            summary.addProperty("mapping","PARTIAL");
            missing.add("BATCH_MAPPING_INCOMPLETE");
        }
        if("inject".equals(str(first,"kind",""))) {
            JsonObject actual=null;
            for(var v:array(observed,"injections")) {
                var request=v.getAsJsonObject();
                if(!Objects.equals(request.get("trial"),row.get("trial")) ||
                        !origin.batch.equals(str(request,"batch",str(request,"alias",""))))continue;
                if(first.has("requestSeq") && !Objects.equals(first.get("requestSeq"),request.get("requestSeq")))continue;
                if(actual!=null) { actual=null;break; }
                actual=request;
            }
            if(actual!=null) {
                var request=view.ref("injections",actual);
                copy(request,actual,"alias","gt","requestSeq","effectiveGt","part","pos","world","dimension","id","count","operation");
                summary.add("request",request);
            } else missing.add("REQUEST_NOT_IDENTIFIED");
        }
        var positions=new JsonArray();
        for(var entry:stock.entrySet()) {
            var holder=entry.getKey();
            var value=entry.getValue();
            var part=value.amounts.get(origin);
            if(part==null || part.high<=0)continue;
            var last=eventRef(value.changed);
            last.addProperty("holder",holder.name);
            last.addProperty("item",holder.item);
            if(!holder.instance.isEmpty())last.addProperty("instance",holder.instance);
            if(!holder.dimension.isEmpty())last.addProperty("dimension",holder.dimension);
            String side=holder.name.equals(str(value.changed,"to",""))?"to":"from";
            if(value.changed.has(side+"World"))last.add("world",value.changed.get(side+"World"));
            last.addProperty("minimum",part.low);
            last.addProperty("maximum",part.high);
            last.addProperty("inTarget",target(holder.name));
            last.addProperty("basis","RECORDED_BALANCE");
            positions.add(last);
        }
        if(positions.isEmpty() && origin.last.has("from")) {
            var last=eventRef(origin.last);
            last.add("holder",origin.last.get("from"));
            last.addProperty("basis","LAST_OBSERVED_SOURCE");
            last.add("departure",origin.last.get("kind"));
            copy(last,origin.last,"fromInstance","fromDimension","fromWorld");
            positions.add(last);
        } else if(positions.isEmpty() && origin.last.has("to")) {
            var last=eventRef(origin.last);
            last.add("holder",origin.last.get("to"));
            last.addProperty("basis","LAST_OBSERVED_DESTINATION");
            copy(last,origin.last,"toInstance","toDimension","toWorld");
            positions.add(last);
        }
        summary.add("lastKnown",positions);
        if(chosen.size()==1) {
            row.add("lastKnown",positions);
            copy(row,summary,"request");
        }
        detail.add(summary);
    }
    private void device(JsonObject event,String side) {
        devices.add(new Device(base(str(event,side,"")),str(event,side+"Instance",""),
                str(event,side+"Dimension",str(event,"dimension",""))));
    }
    private JsonObject transfer(Leg leg,boolean aggregate) {
        var event=leg.event;
        var result=eventRef(event);
        result.addProperty("kind","TRANSFER");
        result.add("movement",event.get("kind"));
        copy(result,event,"from","to","fromInstance","toInstance","fromDimension","toDimension","fromWorld","toWorld",
                "fromBefore","fromAfter","toBefore","toAfter","item","count","components","actor","operation","step",
                "outputItem","outCount","mapping","dimension","result","external","remaining","accepted");
        String from=str(event,"from",""),to=str(event,"to","");
        device(event,"from");
        if(!to.isEmpty())device(event,"to");
        result.addProperty("scope",!leg.paired?"UNASSIGNED_MOVEMENT":!aggregate?"BATCH":
                leg.cargo.keySet().stream().anyMatch(o->o.atTarget)?"TARGET_HISTORY":"SAME_ITEM_ONLY");
        if(target(to) && !target(from))result.addProperty("crossing","ENTER");
        if(target(from) && !target(to))result.addProperty("crossing","LEAVE");
        var portions=new JsonArray();
        for(var e:leg.cargo.entrySet()) {
            if(!chosen.contains(e.getKey()))continue;
            var share=e.getValue();
            var portion=obj("minimum",share.low,"maximum",share.high);
            identity(portion,e.getKey());
            portions.add(portion);
        }
        if(portions.size()==1)copy(result,portions.get(0).getAsJsonObject(),"batch","originSeq","minimum","maximum");
        else if(!portions.isEmpty()) {
            result.add("possibleOrigins",portions);
            result.addProperty("bounds","MARGINAL");
        }
        if(leg.paired && leg.cargo.size()==1) {
            var part=leg.cargo.values().iterator().next();
            int gt=number(event,"gt",0);
            int prior=number(part.earliest,"seq",-1);
            boolean gap=false;
            for(var record:gaps)if(number(record,"seq",-1)>prior && number(record,"seq",-1)<=number(event,"seq",-1)) {
                gap=true;
                break;
            }
            if(!gap && part.low==part.high && gt>=number(part.latest,"gt",0)) {
                result.addProperty("pairingBasis",event.has("fromInstance")?"HOLDER_INSTANCE_BALANCE":"RECORDED_SLOT_BALANCE");
                result.add("previous",eventRef(part.earliest));
                if(part.earliest==part.latest)result.addProperty("elapsedGt",gt-number(part.earliest,"gt",0));
                else {
                    result.add("latestPossiblePrevious",eventRef(part.latest));
                    result.add("elapsedRangeGt",obj("minimum",gt-number(part.latest,"gt",0),
                            "maximum",gt-number(part.earliest,"gt",0)));
                }
            } else result.addProperty("timingMissing",gap?"RECORD_GAP":"ORDER_OR_QUANTITY_UNRESOLVED");
        } else result.addProperty("timingMissing",leg.paired?"ORIGIN_NOT_UNIQUE":"SOURCE_BALANCE_UNRESOLVED");
        if(!event.has("to") && ("remove".equals(str(event,"kind","")) || yes(event,"destinationUnknown",false)))
            result.addProperty("destination","UNKNOWN");
        if(!row.has("firstMovement"))row.add("firstMovement",eventRef(event));
        row.add("lastMovement",eventRef(event));
        return result;
    }
    private void waits(JsonObject history,JsonArray detail,int seq) {
        int count=0;
        for(var v:array(history,"operations")) {
            var op=v.getAsJsonObject();
            if(!"hopper".equals(str(op,"kind","")) || !devices.contains(new Device(str(op,"from",""),
                    str(op,"fromInstance",""),str(op,"dimension",""))) || !through(op,seq))continue;
            String reason=str(op,"reason","");
            if(reason.isEmpty() || number(op,"queuedBefore",0)==0 && number(op,"requested",0)==0)continue;
            var wait=view.ref("history.operations",op);
            wait.addProperty("kind","WAIT");
            wait.addProperty("scope","DEVICE");
            copy(wait,op,"gt","phase","seq","from","fromInstance","to","reason","queuedBefore","attempted","requested",
                    "accepted","operation","step","world","dimension");
            int end=number(op,"throughGt",number(op,"gt",0));
            wait.addProperty("throughGt",Math.min(deadline,end));
            if(end<=deadline)copy(wait,op,"samples","queued");
            boolean refusal=yes(op,"fullForFace",false);
            for(var x:array(op,"offers")) {
                var offer=x.getAsJsonObject();
                if(offer.has("accepted") && number(offer,"accepted",0)<number(offer,"requested",0))refusal=true;
            }
            refusal=refusal && op.has("to") && yes(op,"attempted",false) && op.has("accepted") &&
                    number(op,"requested",0)>number(op,"accepted",0) &&
                    Set.of("RECEIVER_REJECTED","NO_COMPATIBLE_SLOT").contains(reason);
            wait.addProperty("confirmedRejection",refusal);
            if(refusal && !row.has("firstConfirmedRejection")) {
                row.add("firstConfirmedRejection",wait.deepCopy());
                row.add("interruption",obj("scope","DEVICE","status","REJECTION_OBSERVED",
                        "firstRejectionGt",op.get("gt"),"batchInterruption","NOT_ESTABLISHED"));
            }
            detail.add(wait);
            count++;
        }
        row.addProperty("deviceWaitRecords",count);
    }
}
