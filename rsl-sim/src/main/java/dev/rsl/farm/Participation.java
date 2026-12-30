package dev.rsl.farm;

import com.google.gson.*;
import dev.rsl.core.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Every witness covers the same complete set of target chunks for the same player UUID. */
final class Participation {
    private Participation() {}

    private static boolean flag(JsonObject row,String key) {
        return row!=null && row.has(key) && !row.get(key).isJsonNull() && row.get(key).getAsBoolean();
    }
    private static String text(JsonObject row,String key) {
        return row!=null && row.has(key) && row.get(key).isJsonPrimitive()?row.get(key).getAsString():"";
    }
    private static JsonArray rows(JsonObject o,String key) {
        return o!=null && o.has(key) && o.get(key).isJsonArray()?o.getAsJsonArray(key):new JsonArray();
    }

    private static boolean atStation(JsonObject station,JsonObject row,String dimension) {
        if(station==null || !flag(row,"online"))return false;
        String required=station.has("dimension")?text(station,"dimension"):dimension;
        if(!required.equals(text(row,"dimension")) || station.has("mode") &&
                !text(station,"mode").equals(text(row,"mode")))return false;
        var pos=station.getAsJsonObject("pos");
        var actual=rows(row,"position");
        if(pos==null || actual.size()!=3)return false;
        int index=0;
        for(String axis:List.of("x","y","z"))
            if(!pos.has(axis) || pos.get(axis).getAsDouble()!=actual.get(index++).getAsDouble())return false;
        return true;
    }

    private static boolean proven(JsonObject row,String uuid,SpawnTarget target,long origin) {
        if(uuid.isEmpty() || !uuid.equals(text(row,"uuid")) || !flag(row,"selectionComplete")
                || !row.has("eligible") || !row.has("online") || !row.has("loaded")
                || !row.has("blockTicking") || !row.has("entityTicking") || !row.has("firstNativeTime")
                || !row.has("lastNativeTime") || rows(row,"position").size()!=3 || text(row,"mode").isEmpty()
                || text(row,"dimension").isEmpty())return false;
        if(row.get("firstNativeTime").getAsLong()!=origin+row.get("fromGt").getAsInt()
                || row.get("lastNativeTime").getAsLong()!=origin+row.get("toGt").getAsInt())return false;
        boolean eligible=flag(row,"eligible");
        if(eligible && (!flag(row,"online") || !target.dimension().equals(text(row,"dimension"))))return false;
        return switch(text(row,"status")) {
            case "PARTICIPATED" -> eligible && flag(row,"spawnPass") && "localMobCap".equals(text(row,"phase"))
                    && !rows(row,"categories").isEmpty() && row.has("localCap")
                    && rows(row,"categories").asList().stream().allMatch(c->row.getAsJsonObject("localCap").has(c.getAsString()));
            case "NOT_SELECTED" -> eligible && "selection".equals(text(row,"phase"));
            case "INELIGIBLE" -> !eligible && "selection".equals(text(row,"phase"));
            default -> false;
        };
    }

    private static final class Ticks {
        final BitSet known=new BitSet(),eligible=new BitSet(),station=new BitSet(),active=new BitSet();
        final BitSet repeated=new BitSet();
        void add(int lo,int hi,boolean near,boolean here,boolean consulted) {
            int overlap=known.nextSetBit(lo);
            if(overlap>=0 && overlap<hi) {
                var intersect=known.get(lo,hi);
                for(int i=intersect.nextSetBit(0);i>=0;i=intersect.nextSetBit(i+1))repeated.set(lo+i);
            }
            known.set(lo,hi);
            if(near)eligible.set(lo,hi);
            if(here)station.set(lo,hi);
            if(consulted)active.set(lo,hi);
        }
        void restrict(BitSet required) {
            known.andNot(repeated);
            known.and(required);
            eligible.and(known);
            station.and(known);
            active.and(known);
        }
        void intersect(Ticks target,BitSet required) {
            retain(known,target.known,required);
            retain(eligible,target.eligible,required);
            retain(station,target.station,required);
            retain(active,target.active,required);
        }
        private static void retain(BitSet counts,BitSet observed,BitSet required) {
            var missing=(BitSet)required.clone();
            missing.andNot(observed);
            counts.andNot(missing);
        }
    }

    private static void intervals(JsonArray out,String name,SpawnTarget target,BitSet ticks,int start,String reason) {
        for(int i=ticks.nextSetBit(0);i>=0;) {
            int until=ticks.nextClearBit(i);
            out.add(obj("name",name,"target",target,"fromGt",start+i,"toGt",start+until-1,"reason",reason));
            i=ticks.nextSetBit(until);
        }
    }

    static JsonObject summarize(JsonObject raw,Scenario scenario,JsonObject actual,Set<SpawnTarget> requested,
                                int start,int end,JsonObject plan,boolean natural,JsonArray sources) {
        String trial=text(actual,"id");
        boolean afk=flag(plan,"requireAfk"),full=flag(plan,"requireParticipation"),qualified=flag(plan,"requireEligible");
        int duration=end-start;
        var required=new LinkedHashMap<SpawnTarget,BitSet>();
        for(var target:requested) {
            var ticks=new BitSet();
            if(duration>0)ticks.set(0,duration);
            required.put(target,ticks);
        }
        var origins=new LinkedHashMap<SpawnTarget,TreeMap<Integer,Set<String>>>();
        var crossing=new JsonArray();
        var missing=new JsonArray();
        var unidentified=new BitSet();
        if(natural)for(var f:rows(actual.getAsJsonObject("history"),"facts")) {
            var fact=f.getAsJsonObject();
            if(!"naturalSpawn".equals(text(fact,"kind")) || !fact.has("gt"))continue;
            int gt=fact.get("gt").getAsInt(),index=gt-start-1;
            if(index<0 || gt>end || !sources.isEmpty() && sources.asList().stream()
                    .noneMatch(s->FarmSample.matchingSpawn(fact,s.getAsJsonObject())))continue;
            var source=rows(fact,"spawnChunk");
            var birth=rows(fact,"birthChunk");
            String dimension=text(fact,"dimension");
            if(source.size()!=2 || birth.size()!=2 || dimension.isEmpty()) {
                unidentified.set(index);
                missing.add(obj("gt",gt,"uuid",fact.get("uuid"),"reason","MISSING_SPAWN_ORIGIN"));
                continue;
            }
            var origin=new SpawnTarget(dimension,source.get(0).getAsInt(),source.get(1).getAsInt());
            required.computeIfAbsent(origin,k->new BitSet()).set(index);
            origins.computeIfAbsent(origin,k->new TreeMap<>()).computeIfAbsent(gt,k->new LinkedHashSet<>())
                    .add(text(fact,"spawnCategory"));
            if(!source.equals(birth))crossing.add(obj("gt",gt,"uuid",fact.get("uuid"),"dimension",dimension,
                    "spawnChunk",source,"birthChunk",birth,"category",fact.get("spawnCategory")));
        }
        String observer=text(plan,"observer");
        var roster=new LinkedHashMap<String,String>();
        for(String key:Scenario.playerKeys(scenario.conditions())) {
            String name=key.substring("player.".length());
            if(observer.isEmpty() || observer.equals(name))roster.put(name,"");
        }
        if(!observer.isEmpty())roster.putIfAbsent(observer,"");
        for(var e:rows(raw,"players")) {
            var actor=e.getAsJsonObject();
            String name=text(actor,"name");
            if("attach".equals(text(actor,"action")) && trial.equals(text(actor,"trial")) && roster.containsKey(name))
                roster.put(name,text(actor,"uuid"));
        }
        var evidence=new LinkedHashMap<String,Map<SpawnTarget,Ticks>>();
        roster.keySet().forEach(name->{
            var byTarget=new LinkedHashMap<SpawnTarget,Ticks>();
            required.keySet().forEach(target->byTarget.put(target,new Ticks()));
            evidence.put(name,byTarget);
        });
        var periods=new JsonArray();
        var violations=new JsonArray();
        var participants=new JsonObject();
        var totals=new JsonObject();
        long origin=actual.has("nativeT0")?actual.get("nativeT0").getAsLong():Long.MIN_VALUE;
        for(var e:rows(raw,"playerParticipation")) {
            var row=e.getAsJsonObject();
            String name=text(row,"name");
            if(!trial.equals(text(row,"trial")) || !row.has("target") || !row.has("fromGt") || !row.has("toGt"))continue;
            var target=Json.GSON.fromJson(row.get("target"),SpawnTarget.class);
            if(target==null || !required.containsKey(target) || !roster.containsKey(name) && !name.isEmpty())continue;
            int first=Math.max(start+1,row.get("fromGt").getAsInt()),last=Math.min(end,row.get("toGt").getAsInt());
            if(first>last)continue;
            var copy=row.deepCopy();
            copy.addProperty("observedFromGt",first);
            copy.addProperty("observedToGt",last);
            periods.add(copy);
            if(name.isEmpty() || !proven(row,roster.get(name),target,origin)) {
                copy.addProperty("evidence","UNKNOWN");
                continue;
            }
            boolean here=atStation(scenario.conditions().getAsJsonObject("player."+name),row,text(raw,"dimension"));
            copy.addProperty("atStation",here);
            participants.addProperty(name,text(row,"participant"));
            var ticks=evidence.get(name).get(target);
            ticks.add(first-start-1,last-start,flag(row,"eligible"),here,"PARTICIPATED".equals(text(row,"status")));
            if(origins.containsKey(target))for(var birth:origins.get(target).subMap(first,true,last,true).entrySet()) {
                int index=birth.getKey()-start-1;
                if(!flag(row,"spawnPass"))ticks.known.clear(index);
                for(String category:birth.getValue()) {
                    if(category.isEmpty())continue;
                    if(!flag(row.getAsJsonObject("localCap"),category))ticks.known.clear(index);
                    if(!rows(row,"categories").contains(new JsonPrimitive(category)))ticks.active.clear(index);
                }
            }
        }
        var result=obj("targets",requested,"fromGt",start+1,"toGt",end,"participants",participants,
                "basis","observations.json#playerParticipation");
        result.add("participationPeriods",periods);
        if(!crossing.isEmpty())result.add("crossChunkBirths",crossing);
        result.add("byPlayer",totals);
        String witness=null;
        boolean uncertain=roster.isEmpty() || requested.isEmpty() || duration<=0;
        for(var entry:evidence.entrySet()) {
            String name=entry.getKey();
            var aggregate=new Ticks();
            if(!requested.isEmpty() && duration>0)aggregate.add(0,duration,true,true,true);
            aggregate.known.andNot(unidentified);
            aggregate.active.andNot(unidentified);
            boolean interrupted=false;
            for(var chunk:entry.getValue().entrySet()) {
                var ticks=chunk.getValue();
                var need=required.get(chunk.getKey());
                ticks.restrict(need);
                aggregate.intersect(ticks,need);
                var absent=(BitSet)need.clone();
                absent.andNot(ticks.known);
                intervals(missing,name,chunk.getKey(),absent,start+1,"MISSING_PARTICIPATION_EVIDENCE");
                var checks=new LinkedHashMap<String,BitSet>();
                if(afk)checks.put("AFK_INTERRUPTED",ticks.station);
                if(full)checks.put("PARTICIPATION_INTERRUPTED",ticks.active);
                if(qualified)checks.put("ELIGIBILITY_INTERRUPTED",ticks.eligible);
                for(var check:checks.entrySet()) {
                    var gaps=(BitSet)ticks.known.clone();
                    gaps.andNot(check.getValue());
                    if(!gaps.isEmpty())interrupted=true;
                    intervals(violations,name,chunk.getKey(),gaps,start+1,check.getKey());
                }
            }
            var counts=obj("uuid",entry.getValue().isEmpty()?"":roster.get(name),
                    "participationEvidenceGt",aggregate.known.cardinality(),"eligibleGt",aggregate.eligible.cardinality(),
                    "afkGt",aggregate.station.cardinality(),"participatedGt",aggregate.active.cardinality());
            totals.add(name,counts);
            boolean complete=duration>0 && aggregate.known.cardinality()==duration;
            if(!interrupted && complete && witness==null)witness=name;
            else if(!interrupted && !complete)uncertain=true;
        }
        if(witness!=null)result.addProperty("witness",witness);
        String subject=witness!=null?witness:roster.size()==1?roster.keySet().iterator().next():null;
        if(subject!=null)totals.getAsJsonObject(subject).entrySet().forEach(e->result.add(e.getKey(),e.getValue()));
        if(!missing.isEmpty())result.add("missingParticipation",missing);
        if(!violations.isEmpty())result.add("violations",violations);
        if(!natural && !afk && !full && !qualified)result.addProperty("status","NOT_APPLICABLE");
        else if(witness!=null)result.addProperty("status","PASS");
        else if(uncertain) {
            result.addProperty("status","UNKNOWN");
            result.addProperty("reason","MISSING_PARTICIPATION_EVIDENCE");
        } else {
            String owner=text(plan,"responsibility");
            if(owner.isEmpty())owner="unspecified";
            result.addProperty("responsibility",owner);
            result.addProperty("machineViolation","machine".equals(owner));
            result.addProperty("reason",roster.size()>1?"NO_SINGLE_OBSERVER":text(violations.get(0).getAsJsonObject(),"reason"));
            result.addProperty("status",switch(owner) {
                case "script" -> "ERROR";
                case "site","machine" -> "FAIL";
                case "unspecified" -> "INCONCLUSIVE";
                default -> throw new IllegalArgumentException("UNKNOWN_RESPONSIBILITY "+owner);
            });
        }
        return result;
    }
}
