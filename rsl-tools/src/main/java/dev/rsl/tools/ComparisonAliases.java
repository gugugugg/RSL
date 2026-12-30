package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import java.util.*;
import static dev.rsl.tools.ComparisonView.*;

/** Prove that a single nested receiver is exposed directly, without inferring wires from pin names. */
final class ComparisonAliases {
    private final Map<String,String> names=new LinkedHashMap<>();
    final JsonObject binding=new JsonObject();
    String gap;

    private static Map<String,JsonObject> ports(JsonArray rows,String scope) {
        var found=new HashMap<String,JsonObject>();
        var duplicates=new HashSet<String>();
        for(var item:rows) {
            var row=item.getAsJsonObject();
            if(!"port".equals(string(row,"operation"))||!scope.equals(string(row,"scope")))continue;
            String pin=string(row,"name");
            if(found.put(pin,row)!=null)duplicates.add(pin);
        }
        duplicates.forEach(found::remove);
        return found;
    }
    private static boolean same(JsonObject left,JsonObject right,String... fields) {
        if(left==null||right==null)return false;
        for(String k:fields)if(!Objects.equals(left.get(k),right.get(k)))return false;
        return true;
    }
    private static JsonObject receiver(JsonArray rules,String scope,JsonObject model) {
        return one(rules,r->"timing".equals(string(r,"operation"))&&scope.equals(string(r,"scope"))&&
                same(r,model,"clock","instance")&&Objects.equals(r.get("path"),model.get("instance")));
    }
    ComparisonAliases(ComparisonView view,JsonObject model) {
        gap=bind(view,model);
        binding.addProperty("status",gap==null?"VERIFIED":"UNRESOLVED");
        if(gap!=null)binding.addProperty("reason",gap);
    }
    private String bind(ComparisonView view,JsonObject model) {
        String path=string(model,"instance"),clock=string(model,"clock");
        binding.addProperty("instance",path);
        binding.addProperty("receiverClock",clock);
        var rules=array(view.report,"obligations");
        var deps=view.spec.dependencies();
        var publicRule=receiver(rules,"PUBLIC",model);
        if(publicRule==null||!model.equals(publicRule.get("model")))return "MISSING_PUBLIC_RECEIVER_MODEL";
        binding.add("publicRequirement",publicRule.get("id"));
        binding.add("definition",publicRule.get("definition"));
        var metadata=view.bp.metadata();
        if(publicRule.has("behaviorProvider")) {
            var provider=publicRule.get("behaviorProvider");
            var chosen=one(array(metadata,"implementations"),r->path.equals(string(r,"instance")));
            var implementation=receiver(rules,"IMPLEMENTATION",model);
            if(chosen==null||!provider.equals(chosen.get("using"))||implementation==null||
                    !path.equals(string(implementation,"implementationPath"))||!same(implementation,publicRule,"part")||
                    !provider.equals(implementation.get("implementation"))||!provider.equals(implementation.get("definition"))||
                    !model.equals(implementation.get("model")))return "UNCONFIRMED_BEHAVIOR_PROVIDER";
            binding.add("behaviorProvider",provider);
            binding.add("implementationRequirement",implementation.get("id"));
        }
        var original=receiver(array(deps,"obligations"),"ACCEPTANCE",model);
        if(original!=null) {
            var accepted=receiver(rules,"ACCEPTANCE",model);
            if(!same(original,accepted,"id","originId","originalScope","model","definition","part","rule",
                    "inputs","outputs","indices","windowGt","observation")||!same(publicRule,accepted,"part","definition"))
                return "UNCONFIRMED_ACCEPTANCE_RECEIVER";
            if(accepted.has("candidateCheckId")) {
                if(!Objects.equals(publicRule.get("id"),accepted.get("candidateCheckId")))
                    return "UNCONFIRMED_ACCEPTANCE_RECEIVER";
            } else if(!Objects.equals(publicRule.get("id"),accepted.get("originId"))) {
                // A different gate graph has a different timing predicate. Obligations.merge deliberately
                // leaves the old and new checks separate. Match their public receiver, never their proofs.
                if(!"PUBLIC".equals(string(original,"originalScope"))||!original.has("originId")||
                        !("acceptance/"+string(original,"originId")).equals(string(original,"id"))||
                        !original.has("model")||model.equals(original.get("model"))||
                        !same(original,publicRule,"path","instance","clock","localClock","inputs","outputs",
                                "rule","indices","observation","windowGt"))
                    return "UNCONFIRMED_ACCEPTANCE_RECEIVER";
                binding.addProperty("separateAcceptanceModel",true);
                binding.add("acceptanceOrigin",original.get("originId"));
            }
            binding.add("acceptanceRequirement",original.get("id"));
        }
        var traces=ports(array(object(metadata,"traceData"),"ports"),"PUBLIC");
        var frozen=ports(array(deps,"obligations"),"ACCEPTANCE");
        var required=new HashSet<String>();
        required.add(clock);
        for(var input:array(model,"inputs"))required.add(input.getAsString());
        for(var gate:array(model,"gates")) {
            var node=gate.getAsJsonObject();
            if("input".equals(string(node,"kind")))required.add(string(node,"name"));
        }
        required.addAll(object(model,"outputBits").keySet());
        for(var port:view.bp.ports()) {
            String pin=port.name();
            var visited=new HashSet<String>();
            while(visited.add(pin)) {
                var row=traces.get(pin);
                if(!same(row,frozen.get(pin),"target","type","direction","part","path","lane","aggregate")||
                        !port.direction().equals(string(row,"direction"))||!port.type().equals(string(row,"type"))||
                        !port.part().equals(string(row,"part"))||!port.face().equals(string(row,"face"))||
                        !Json.GSON.toJsonTree(port.pos()).equals(row.get("pos")))break;
                if(required.contains(pin)&&path.equals(string(row,"path"))) {
                    if(names.putIfAbsent(pin,port.name())!=null)return "AMBIGUOUS_RECEIVER_ALIAS";
                    break;
                }
                if(!row.has("target"))break;
                pin=string(row,"target");
            }
        }
        if(!names.keySet().containsAll(required))return "UNCONFIRMED_RECEIVER_ALIASES";
        if(original!=null&&original.has("model")) {
            var prior=object(original,"model");
            if(!names.keySet().containsAll(object(prior,"outputBits").keySet()))return "UNCONFIRMED_FROZEN_ALIASES";
            for(var input:array(prior,"inputs"))if(!names.containsKey(input.getAsString()))return "UNCONFIRMED_FROZEN_ALIASES";
        }
        binding.addProperty("publicClock",names.get(clock));
        binding.addProperty("verifiedPins",names.size());
        binding.addProperty("basis","traceData.ports.target + frozen port obligations + physical contacts");
        return null;
    }
    String external(String pin) { return names.get(pin); }

    /** Project only the I/O names used by the request preview. Keep the archived model intact. */
    JsonObject project(JsonObject model) {
        var projected=fields(model,"instance","windowGt","registers");
        projected.addProperty("clock",external(string(model,"clock")));
        for(String k:List.of("inputs","outputs")) {
            var names=new JsonArray();
            for(var item:array(model,k))names.add(external(item.getAsString()));
            projected.add(k,names);
        }
        var outputs=new JsonObject();
        object(model,"outputBits").entrySet().forEach(e->outputs.add(external(e.getKey()),e.getValue()));
        projected.add("outputBits",outputs);
        var gates=new JsonArray();
        for(var item:array(model,"gates")) {
            var gate=item.getAsJsonObject();
            if("input".equals(string(gate,"kind"))) {
                gate=gate.deepCopy();
                gate.addProperty("name",external(string(gate,"name")));
            }
            gates.add(gate);
        }
        projected.add("gates",gates);
        return projected;
    }
}
