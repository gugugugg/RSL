package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Json;
import dev.rsl.core.Installation;
import dev.rsl.core.Pos;
import dev.rsl.core.Scenario;
import dev.rsl.core.TrialArchive;
import java.util.*;

/** Match each installation requirement to the selected run. The native installer writes cells
 * only after checking the installed type, settings and canSurvive without the input fixtures. */
final class InstallationEvidence {
    private record Group(String part,String owner,String block) {}
    private final Map<Group,Set<Pos>> required=new HashMap<>();
    private final Set<Group> supported=new HashSet<>();
    private final JsonObject site;
    private final boolean siteSatisfied;
    private final Blueprint bp;

    private static String text(JsonObject row,String key) {
        return row!=null && row.has(key)&& !row.get(key).isJsonNull()?row.get(key).getAsString():"";
    }
    private static JsonArray rows(JsonObject data,String key) {
        return data!=null && data.has(key)?data.getAsJsonArray(key):new JsonArray();
    }

    private InstallationEvidence(Blueprint bp,Scenario scenario,JsonObject raw) {
        this.bp=bp;
        site=raw.getAsJsonObject("site");
        siteSatisfied=site!=null && "PASS".equals(dev.rsl.core.SiteCase.verdict(bp,scenario,raw));
        var offsets=new HashMap<String,Pos>();
        for (var part:bp.parts()) offsets.put(part.id(),scenario.mount(part.id()).sub(part.anchor()));
        for (var c:bp.cells()) if (c.material())
            required.computeIfAbsent(new Group(c.part(),c.owner(),c.block()),k->new HashSet<>()).add(c.pos());
        supported.addAll(required.keySet());
        if(!raw.has("isolation")) {
            if(compatible(raw,bp))confirm(raw,offsets);
            else supported.clear();
        } else {
            var verified=Collections.newSetFromMap(new IdentityHashMap<JsonArray,Boolean>());
            var seen=new HashSet<String>();
            for(var entry:rows(raw,"trials")) {
                String id=text(entry.getAsJsonObject(),"id");
                if(!seen.add(id)) {supported.clear();break;}
                var observed=TrialArchive.observationsFor(raw,id);
                if(!compatible(observed,bp)) {supported.clear();break;}
                if(verified.add(observed.getAsJsonArray("cells")))confirm(observed,offsets);
            }
            if(scenario.trials().stream().anyMatch(t->!seen.contains(t.id())))supported.clear();
        }
    }
    static boolean compatible(JsonObject raw,Blueprint bp) {
        var check=raw.getAsJsonObject("profileCheck");
        return "COMPATIBLE".equals(text(check,"status")) &&
                (!check.has("compiled") || bp.profileId().equals(text(check,"compiled"))) &&
                rows(check,"conflicts").isEmpty();
    }
    /** Each world's native receipt also covers material without a support obligation. */
    static String trialIssue(Blueprint bp,JsonObject raw,JsonObject selected) {
        if(!raw.has("isolation"))return null;
        if(raw.has("profileCheck") && !compatible(selected,bp))return "TRIAL_PROFILE_MISMATCH";
        if(rows(raw,"cells").size()!=rows(selected,"cells").size())return "TRIAL_INSTALLATION_MISMATCH";
        for(var item:rows(selected,"cells")) {
            var cell=item.getAsJsonObject();
            if(!text(cell,"actualState").startsWith("Block{"+text(cell,"block")+"}") ||
                    !new JsonPrimitive(true).equals(cell.get("canSurvive")))return "TRIAL_INSTALLATION_MISMATCH";
        }
        return null;
    }
    private void confirm(JsonObject raw,Map<String,Pos> offsets) {
        var installed=new HashMap<Group,Set<Pos>>();
        for (var entry:rows(raw,"cells")) {
            var row=entry.getAsJsonObject();
            var key=new Group(text(row,"part"),text(row,"owner"),text(row,"block"));
            if (!required.containsKey(key)) continue;
            var local=Json.GSON.fromJson(row.get("local"),Pos.class);
            var world=Json.GSON.fromJson(row.get("world"),Pos.class);
            if (local==null || !local.add(offsets.get(key.part)).equals(world)) continue;
            if (!text(row,"actualState").startsWith("Block{"+key.block+"}") ||
                    !new JsonPrimitive(true).equals(row.get("canSurvive"))) continue;
            if (!installed.computeIfAbsent(key,k->new HashSet<>()).add(local))
                supported.remove(key);
        }
        supported.removeIf(group->!required.get(group).equals(installed.get(group)));
    }
    private boolean support(JsonObject check) {
        var key=new Group(text(check,"part"),text(check,"owner"),text(check,"block"));
        var cells=required.get(key);
        return cells!=null && supported.contains(key) &&
                check.has("count") && check.get("count").getAsInt()==cells.size();
    }
    private boolean environment(JsonObject check) {
        if (!siteSatisfied) return false;
        if ("UNKNOWN".equals(text(site,"status"))) {
            var references=new JsonArray();
            for(var entry:rows(site,"unknown")) {
                var fact=entry.getAsJsonObject();
                var rule=fact.getAsJsonObject("rule");
                var source=rule!=null?rule.get("source"):fact;
                if(source==null || !source.isJsonObject())continue;
                var predicate=source.getAsJsonObject();
                if(text(predicate,"instance").equals(text(check,"path"))
                        && text(predicate,"part").equals(text(check,"part"))
                        && text(predicate,"text").equals(text(check,"text").strip()))references.add(fact.get("id"));
            }
            if(!references.isEmpty()) {
                check.add("assumptions",references);
                check.addProperty("observedStatus","UNKNOWN");
                return true;
            }
        }
        for (var item:rows(bp.metadata(),"requires")) {
            var group=item.getAsJsonObject();
            if (!text(group,"instance").equals(text(check,"path")) || !text(group,"part").equals(text(check,"part"))
                    || !Objects.equals(group.get("regions"),check.get("regions"))) continue;
            for (var chunk:rows(site,"chunks")) {
                var area=chunk.getAsJsonObject();
                if (!text(area,"part").equals(text(check,"part"))) continue;
                for (var row:rows(area,"checks")) {
                    var result=row.getAsJsonObject();
                    if (!text(result,"status").equals("PASS")) continue;
                    var rule=result.getAsJsonObject("rule");
                    if (rule==null || !rule.has("source") || !rule.get("source").isJsonObject()) continue;
                    var source=rule.getAsJsonObject("source");
                    if (Objects.equals(source.get("span"),group.get("source")) &&
                            text(source,"instance").equals(text(check,"path")) &&
                            text(source,"text").equals(text(check,"text").strip())) return true;
                }
            }
        }
        return false;
    }
    private static void retained(Blueprint bp,Scenario scenario,JsonObject raw,JsonObject check) {
        String part=text(check,"part");
        Pos local=Json.GSON.fromJson(check.get("pos"),Pos.class);
        if(part.isEmpty() || local==null)return;
        var placement=Installation.of(bp,scenario);
        var world=placement.world(part,local);
        var matched=new JsonArray();
        var status=Judge.Status.PASS;
        for(var trial:scenario.trials()) {
            int seen=0;
            for(var entry:rows(raw,"keepExisting")) {
                var row=entry.getAsJsonObject();
                if(!trial.id().equals(text(row,"trial"))||!part.equals(text(row,"part"))||
                        !Objects.equals(check.get("pos"),row.get("pos")) || !Objects.equals(check.get("slot"),row.get("slot")) ||
                        !text(check,"entityName").equals(text(row,"entityName")))continue;
                seen++; matched.add(row);
                String holder=text(row,row.has("holderId")?"holderId":"id");
                if("ERROR".equals(text(row,"status")) ||
                        !holder.isEmpty() && !holder.equals(text(check,"holderId")) ||
                        row.has("world") && !world.equals(Json.GSON.fromJson(row.get("world"),Pos.class)) ||
                        row.has("dimension") && !placement.dimension(part).equals(text(row,"dimension")) ||
                        row.has("before") && row.has("installed") && !row.get("before").equals(row.get("installed")))
                    status=Judge.Status.ERROR;
                else if(!"PASS".equals(text(row,"status")) || !row.has("before") || !row.get("before").isJsonObject() ||
                        !row.has("installed") || holder.isEmpty() || !row.has("world") || !row.has("dimension"))
                    status=status.merge(Judge.Status.INCONCLUSIVE);
            }
            if(seen==0)status=status.merge(Judge.Status.INCONCLUSIVE);
            else if(seen>1)status=Judge.Status.ERROR;
        }
        if(matched.isEmpty())status=Judge.Status.INCONCLUSIVE;
        check.add("trials",matched);
        check.addProperty("basis","observations.json#keepExisting");
        check.addProperty("status",status.name());
    }
    static void resolve(Blueprint bp,Scenario scenario,JsonObject raw,JsonArray obligations) {
        InstallationEvidence evidence=null;
        for (var item:obligations) {
            var check=item.getAsJsonObject();
            String op=text(check,"operation");
            if (op.equals("keepExisting") && scenario.timingSemantics()) {
                retained(bp,scenario,raw,check);continue;
            }
            if (!(op.equals("support")||op.equals("environment"))) continue;
            boolean support=op.equals("support");
            String rule=text(check,"rule");
            // A manual placement can be checked in this world even when the catalog
            // has no rule for predicting support. This says nothing about behavior.
            if (!rule.equals("WORLD") && !(support && rule.equals("UNSUPPORTED"))) continue;
            if (evidence==null) evidence=new InstallationEvidence(bp,scenario,raw);
            if (support?evidence.support(check):evidence.environment(check)) {
                check.addProperty("status","PASS");
                check.addProperty("basis",support?"observations.json#cells":check.has("assumptions")
                        ?"observations.json#site/assumptionCase":"observations.json#site/chunks/checks");
            }
        }
    }
}
