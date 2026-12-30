package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static dev.rsl.core.Json.obj;
import static dev.rsl.sim.TimingTrace.*;

/** Check the physical handoff before evaluating any cycle against a saved initial state. */
final class LogicWorldEvidence {
    private final Map<Integer,String> keys=new LinkedHashMap<>();
    private final Map<JsonObject,JsonObject> original=new IdentityHashMap<>();
    private final boolean reopen;
    private final JsonObject saved,start,end;
    private final JsonObject timing;

    static LogicWorldEvidence inspect(Blueprint bp,Scenario spec,JsonObject raw,JsonArray obligations) {
        var world=raw.has("world") && raw.get("world").isJsonObject()?raw.getAsJsonObject("world"):null;
        if(!spec.conditions().has("logicWorld")) {
            if(world!=null && world.has("logicWorld"))throw new Contradiction("未冻结 logicWorld");
            return null;
        }
        return new LogicWorldEvidence(bp,spec,raw,world,obligations);
    }

    private static void require(boolean condition,String field) {
        if(!condition)throw new Contradiction("logicWorld "+field);
    }

    private static JsonObject part(JsonObject parent,String key) {
        if(parent==null || !parent.has(key))throw new Gap("logicWorld "+key);
        require(parent.get(key).isJsonObject(),key);
        return parent.getAsJsonObject(key);
    }

    private static void equal(JsonObject record,String key,JsonElement expected) {
        if(!record.has(key) || expected==null)throw new Gap("logicWorld "+key);
        require(record.get(key).equals(expected),key);
    }

    private static String fingerprint(JsonObject marker) {
        // WorldCopy freezes these exact UTF-8 bytes alongside level.dat and the region files.
        try {
            var digest=MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(Json.GSON.toJson(marker).getBytes(StandardCharsets.UTF_8)));
        } catch(NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }

    private LogicWorldEvidence(Blueprint bp,Scenario spec,JsonObject raw,JsonObject world,JsonArray obligations) {
        var mode=text(spec.conditions(),"logicWorld");
        reopen=mode.equals("reopen");
        var record=part(world,"logicWorld");
        saved=part(record,"saved");
        require(Semantics.isV4(Semantics.revision(spec.dependencies())) && (reopen || mode.equals("save"))
                && mode.equals(text(record,"mode")) && (reopen?"reused":"installed").equals(text(record,"installation"))
                && (reopen?"copy":"empty").equals(text(world,"kind"))
                && text(world,"kind").equals(text(part(spec.conditions(),"world"),"kind"))
                && spec.trials().size()==1 && bp.parts().size()==1,"mode");
        require("rsl.logicSave/1".equals(text(saved,"format")),"format");
        for(var key:List.of("candidateId","designId","profileId","minecraft","seed"))equal(saved,key,raw.get(key));
        var installation=Installation.of(bp,spec);
        equal(saved,"parts",Json.GSON.toJsonTree(installation.parts()));
        for(var key:List.of("runId","specId","planId","trial","nativeTime","gt","drivers","rises"))
            if(!saved.has(key))throw new Gap("logicWorld saved."+key);
        if(rows(raw,"trials").size()!=1)throw new Gap("logicWorld trials");
        var trial=rows(raw,"trials").get(0).getAsJsonObject();
        var samples=rows(trial,"samples");
        if(samples.isEmpty())throw new Gap("logicWorld samples");
        if(reopen) {
            var baseline=part(spec.dependencies(),"worldBaseline");
            equal(world,"worldRevision",baseline.get("revision"));
            equal(part(baseline,"files"),"rsl/logic-save.json",new JsonPrimitive(fingerprint(saved)));
            require(!text(saved,"runId").equals(text(raw,"runId")) && rows(baseline,"missing").isEmpty(),"source");
            var setup=rows(trial,"setupSamples");
            var first=(setup.isEmpty()?samples:setup).get(0).getAsJsonObject();
            equal(saved,"drivers",first.get("drivers"));
        } else {
            for(var key:List.of("runId","specId","planId"))equal(saved,key,raw.get(key));
            equal(saved,"trial",trial.get("id"));
            equal(saved,"gt",trial.get("duration"));
            equal(saved,"drivers",samples.get(samples.size()-1).getAsJsonObject().get("drivers"));
        }
        var trace=part(raw,"logicTrace");
        require("rsl.logicTrace/1".equals(text(trace,"format")),"logicTrace");
        String first=reopen?"reopened":"installed";
        String part=bp.parts().getFirst().id();
        var layout=part(bp.metadata(),"logic");
        var initial=new JsonObject();
        var byPos=new HashMap<Pos,String>();
        for(var item:rows(layout,"registers")) {
            var reg=item.getAsJsonObject();
            var coords=reg.getAsJsonArray("storage");
            var local=new Pos(coords.get(0).getAsInt(),coords.get(1).getAsInt(),coords.get(2).getAsInt());
            var key=part+"/"+installation.world(part,local).key();
            require(keys.put(number(reg,"old"),key)==null && byPos.put(local,key)==null,"registers "+key);
            initial.add(key,reg.get("initial"));
        }
        if(keys.isEmpty())throw new Gap("logicWorld registers");
        var attached=new HashMap<String,String>();
        var cells=new HashMap<Pos,Blueprint.Cell>();
        for(var cell:bp.cells())if(cell.material())cells.put(cell.pos(),cell);
        for(var item:rows(raw,"cells")) {
            var row=item.getAsJsonObject();
            var local=pos(part(row,"local"));
            var cell=cells.remove(local);
            require(cell!=null && part.equals(text(row,"part")) && cell.block().equals(text(row,"block"))
                    && text(row,"actualState").startsWith("Block{"+cell.block()+"}")
                    && installation.world(part,local).equals(pos(part(row,"world")))
                    && "true".equals(text(row,"canSurvive")),"cell "+local);
            if(byPos.containsKey(local))attached.put(byPos.get(local),text(row,"actualState"));
        }
        if(!cells.isEmpty())throw new Gap("logicWorld 缺失方块 "+cells.keySet().iterator().next());
        var phases=Map.of(first,new JsonObject(),"timelineStart",new JsonObject(),"timelineEnd",new JsonObject());
        for(var item:rows(trace,"storage")) {
            var row=item.getAsJsonObject();
            var key=byPos.get(pos(part(row,"local")));
            var phase=text(row,"phase");
            var snapshot=phases.get(phase);
            var lit=row.get("observedLit");
            if(lit==null)throw new Gap("logicWorld observedLit "+key);
            var block=text(row,"block");
            require(snapshot!=null && key!=null && !snapshot.has(key)
                    && key.equals(text(row,"part")+"/"+pos(part(row,"world")).key())
                    && lit.isJsonPrimitive() && lit.getAsJsonPrimitive().isBoolean()
                    && block.contains("lit="+lit.getAsBoolean()) && block.contains("copper_bulb}")
                    && (!phase.equals(first) || block.equals(attached.get(key))),phase+" "+key);
            snapshot.add(key,lit);
        }
        for(var entry:phases.entrySet())if(entry.getValue().size()!=keys.size())
            throw new Gap("logicWorld storage "+entry.getKey());
        start=phases.get(first);
        end=phases.get("timelineEnd");
        require(start.equals(phases.get("timelineStart")),"timelineStart");
        require(start.equals(reopen?part(saved,"storage"):initial),first);
        if(!reopen)equal(saved,"storage",end);
        for(var item:obligations) {
            var check=item.getAsJsonObject();
            if(!"timing".equals(text(check,"operation")) || !check.has("model") || !text(check,"path").isEmpty())continue;
            var model=part(check,"model");
            require(rows(model,"registers").size()==keys.size() && text(model,"clock").equals(text(layout,"clock")),"model");
            for(var reg:rows(model,"registers")) {
                var bit=reg.getAsJsonObject();
                var key=keys.get(number(bit,"read"));
                require(key!=null && initial.get(key).equals(bit.get("initial")),"initial "+key);
            }
            original.put(check,model);
        }
        if(original.isEmpty())throw new Gap("logicWorld timing.model");
        timing=original.keySet().iterator().next();
        if(reopen) {
            require(replay(original.get(timing),rows(saved,"rises")).equals(start),"saved.rises");
            original.forEach((check,model)->{
                var copy=model.deepCopy();
                for(var reg:rows(copy,"registers")) {
                    var bit=reg.getAsJsonObject();
                    bit.add("initial",start.get(keys.get(number(bit,"read"))));
                }
                check.add("model",copy);
            });
        }
    }

    private static Pos pos(JsonObject point) {
        return new Pos(number(point,"x"),number(point,"y"),number(point,"z"));
    }

    private JsonObject replay(JsonObject model,JsonArray rises) {
        var bank=model.deepCopy();
        var outputs=new JsonObject();
        keys.forEach((read,key)->outputs.addProperty(key,read));
        bank.add("outputBits",outputs);
        var reference=new LogicReference(bank);
        var levels=new LinkedHashMap<String,Boolean>();
        if(rises.isEmpty())throw new Gap("logicWorld rises");
        for(var edge:rises) {
            var pins=edge.getAsJsonObject();
            require(pins.size()==rows(model,"inputs").size(),"inputs");
            for(var input:rows(model,"inputs")) {
                var pin=input.getAsString();
                var value=pins.get(pin);
                if(value==null)throw new Gap("logicWorld "+pin);
                require(value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean(),pin);
                levels.put(pin,value.getAsBoolean());
            }
            reference.rise(levels);
        }
        return Json.GSON.toJsonTree(reference.outputs(levels)).getAsJsonObject();
    }

    private static void fromSave(JsonObject summary) {
        summary.addProperty("coldStart","NOT_RUN");
        summary.addProperty("initialSource","savedWorld");
        for(var row:rows(summary,"trials")) {
            var trial=row.getAsJsonObject();
            trial.addProperty("coldStart","NOT_RUN");
            for(var observation:rows(trial,"observations"))observation.getAsJsonObject().addProperty("unassisted",false);
        }
    }

    boolean finish(JsonObject protocol) {
        var model=part(timing,"model");
        if(reopen) {
            original.forEach((check,declared)->{
                check.add("model",declared);
                if(check.has("initialState"))fromSave(part(check,"initialState"));
            });
            for(var item:rows(protocol,"checks"))if(text(item.getAsJsonObject(),"operation").equals("initialState"))
                fromSave(item.getAsJsonObject());
        }
        if(!text(timing,"status").equals("PASS"))return true;
        var edges=new JsonArray();
        for(var trial:rows(timing,"trials"))for(var cycle:rows(trial.getAsJsonObject(),"cycles"))
            edges.add(part(cycle.getAsJsonObject(),"inputs"));
        if(!reopen)equal(saved,"rises",edges);
        return replay(model,edges).equals(end);
    }

    JsonObject summary() {
        return obj("mode",reopen?"reopen":"save","installation",reopen?"reused":"installed",
                "sourceRunId",saved.get("runId"),"registerCount",keys.size(),"initial",start,"final",end);
    }
}
