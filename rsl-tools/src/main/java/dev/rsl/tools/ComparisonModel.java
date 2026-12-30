package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.ComparisonView.*;

/** Independent state for one contract, advanced only by its own verified physical windows. */
final class ComparisonModel {
    private final ComparisonTrial trial;
    private final JsonObject model;
    private final LogicReference reference;
    private final Map<Integer,JsonObject> cycles=new LinkedHashMap<>();
    private final Set<String> inputs=new LinkedHashSet<>();
    private String stop;
    private final Iterator<JsonObject> order;

    ComparisonModel(ComparisonTrial trial,JsonObject timing,String name) {
        this.trial=trial;
        model=timing.getAsJsonObject("model");
        reference=new LogicReference(model);
        for(var pin:array(model,"inputs"))if(!pin.equals(model.get("clock")))inputs.add(pin.getAsString());
        var proof=one(array(timing,"trials"),t->trial.id.equals(string(t,"trial")));
        for(var elem:array(proof,"cycles")) {
            var cycle=elem.getAsJsonObject();
            int seq=number(object(cycle,"edge"),"seq");
            if(seq<0||cycles.put(seq,cycle)!=null)stop="UNCERTAIN_EDGE_SEQUENCE";
        }
        order=cycles.values().iterator();
        var state=one(array(object(timing,"initialState"),"trials"),t->trial.id.equals(string(t,"trial")));
        String witness=initial(state);
        var initialRow=trial.row("initial",0);
        initialRow.addProperty("phase","pre");
        initialRow.addProperty("model",name);
        initialRow.addProperty("registerBits",array(model,"registers").size());
        initialRow.addProperty("witness",witness);
        if(!witness.equals("DIRECT_OUTPUTS")&&!witness.equals("RECORDED_STORAGE"))stop=witness;
        if(proof==null)stop="MISSING_CLOCK_AUDIT";
        if(stop!=null) {
            initialRow.addProperty("status","UNRESOLVED");
            initialRow.addProperty("gap",stop);
        } else initialRow.addProperty("status","MATCH");
        var initialSample=trial.sample("timeline",0,"pre");
        if(initialSample!=null)trial.link(initialRow,"samples",initialSample);
    }

    private String initial(JsonObject state) {
        var obs=one(array(state,"observations"),o->number(object(o,"at"),"gt")==0&&
                "pre".equals(string(object(o,"at"),"phase")));
        if(obs==null||!"PASS".equals(string(state,"status"))||!object(obs,"initial").equals(object(obs,"observed"))
                ||object(obs,"observed").isEmpty())return "UNCONFIRMED_INITIAL_OUTPUTS";
        var pre=object(trial.sample("timeline",0,"pre"),"values");
        var direct=new HashSet<Integer>();
        var reads=new HashSet<Integer>();
        for(var item:array(model,"registers"))reads.add(number(item.getAsJsonObject(),"read"));
        for(var bit:object(model,"outputBits").entrySet()) {
            // The initial-state contract witnesses register reads. Combinational outputs are checked after settling.
            if(!reads.contains(bit.getValue().getAsInt()))continue;
            var seen=object(obs,"observed").get(bit.getKey());
            if(seen==null||seen.isJsonNull()||!Objects.equals(level(pre,trial.view.external(bit.getKey())),seen.getAsBoolean()))
                return "UNCONFIRMED_INITIAL_OUTPUTS";
            direct.add(bit.getValue().getAsInt());
        }
        var hidden=new LinkedHashMap<String,Boolean>();
        var gates=array(model,"gates");
        for(var item:array(model,"registers")) {
            var reg=item.getAsJsonObject();
            int bit=number(reg,"read");
            if(!direct.contains(bit))hidden.put(string(gates.get(bit).getAsJsonObject(),"name"),yes(reg,"initial"));
        }
        if(hidden.isEmpty())return "DIRECT_OUTPUTS";
        var trace=object(trial.view.observed,"logicTrace");
        if(!"rsl.logicTrace/1".equals(string(trace,"format"))||!"ports+storage".equals(string(trace,"eventScope")))
            return "MISSING_INITIAL_STORAGE";
        var logic=object(trial.view.bp.metadata(),"logic");
        var slots=new HashMap<String,JsonObject>();
        var declared=new HashMap<Integer,JsonObject>();
        for(var e:array(logic,"registers")) {
            var reg=e.getAsJsonObject();
            declared.put(number(reg,"old"),reg);
        }
        for(var e:array(logic,"nodes")) {
            var node=e.getAsJsonObject();
            if(!"register".equals(string(node,"op")))continue;
            var reg=declared.get(number(node,"id"));
            if(reg!=null&&slots.put(string(node,"name"),reg)!=null)return "AMBIGUOUS_STORAGE_MAPPING";
        }
        var storage=new HashMap<String,JsonObject>();
        for(var e:array(trace,"storage")) {
            var bulb=e.getAsJsonObject();
            if(bulb.has("trial")&&!trial.id.equals(string(bulb,"trial")))continue;
            if(!bulb.has("trial")&&trial.view.spec.trials().size()!=1)return "AMBIGUOUS_TRIAL_STORAGE";
            String key=string(bulb,"phase")+"|"+string(object(bulb,"source"),"path");
            if(storage.put(key,bulb)!=null)return "AMBIGUOUS_STORAGE_MAPPING";
        }
        var positions=new HashSet<String>();
        for(var bit:hidden.entrySet()) {
            var slot=slots.get(bit.getKey());
            var xyz=array(slot,"storage");
            if(xyz.size()!=3||yes(slot,"initial")!=bit.getValue())return "MISSING_INITIAL_STORAGE";
            var p=new Pos(xyz.get(0).getAsInt(),xyz.get(1).getAsInt(),xyz.get(2).getAsInt());
            String path=string(logic,"instance")+"."+bit.getKey();
            for(String phase:List.of("installed","timelineStart")) {
                var bulb=storage.get(phase+"|"+path);
                String part=string(bulb,"part");
                if(bulb==null||part.isEmpty()||!positions.add(phase+"|"+part+"|"+p)||
                        !Json.GSON.toJsonTree(p).equals(bulb.get("local"))||
                        !Json.GSON.toJsonTree(trial.view.installation.world(part,p)).equals(bulb.get("world"))||
                        !new JsonPrimitive(bit.getValue()).equals(bulb.get("observedLit"))||
                        !bit.getValue().toString().equals(string(bulb,"installedLit")))return "UNCONFIRMED_INITIAL_STORAGE";
            }
        }
        return "RECORDED_STORAGE";
    }
    JsonObject cycle(int seq) { return cycles.get(seq); }
    String stop() { return stop; }
    void halt(String reason) { if(stop==null)stop=reason; }

    JsonObject atStart(JsonObject sample) {
        if(stop!=null||sample==null)return null;
        var levels=object(sample,"values");
        var bits=new LinkedHashMap<String,Boolean>();
        for(String pin:inputs) {
            var actual=level(levels,trial.view.external(pin));
            if(actual==null)return null;
            bits.put(pin,actual);
        }
        return trial.view.words(trial.view.external(reference.outputs(bits)));
    }

    Map<String,Boolean> rise(JsonObject event,Map<String,Boolean> bits) {
        if(stop!=null)return null;
        var cycle=cycle(number(event,"seq"));
        if(cycle==null||!order.hasNext()||order.next()!=cycle) {
            halt("UNCERTAIN_EDGE_SEQUENCE");
            return null;
        }
        var at=object(cycle,"edge");
        if(number(event,"gt")!=number(at,"gt")||!Objects.equals(event.get("world"),at.get("world"))||
                !Objects.equals(event.get("part"),at.get("part"))||!Objects.equals(event.get("dimension"),at.get("dimension"))||
                !Objects.equals(event.get("actionSeq"),at.get("actionSeq"))||!Objects.equals(event.get("phase"),at.get("nativePhase")))
            halt("EDGE_BINDING_MISMATCH");
        if(!cycle.has("expected")||"UNEXECUTED".equals(string(cycle,"outputsStatus")))halt("UNCONFIRMED_SAMPLING_WINDOW");
        var received=new LinkedHashMap<String,Boolean>();
        for(String pin:inputs) {
            var bit=bits.get(trial.view.external(pin));
            if(bit==null||!new JsonPrimitive(bit).equals(object(cycle,"inputs").get(pin)))halt("UNCONFIRMED_INPUT");
            received.put(pin,bit);
        }
        if(stop!=null)return null;
        reference.rise(received);
        var values=reference.outputs(received);
        if(!Json.GSON.toJsonTree(values).equals(cycle.get("expected"))) {
            halt("REFERENCE_DISAGREEMENT");
            return null;
        }
        return trial.view.external(values);
    }
}
