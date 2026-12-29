package dev.rsl.core;

import com.google.gson.*;
import java.util.*;

import static dev.rsl.core.Json.obj;

/** A conditional site is a separate result. The original checks and UNKNOWN verdict remain observable. */
public final class SiteCase {
    private SiteCase() {}

    private static String reference(Blueprint bp,Scenario plan,JsonObject site,JsonObject fact) {
        var environment=plan.conditions().deepCopy();
        for(var key:List.of("assumptions","coverage","teardown","probes"))environment.remove(key);
        var world=plan.dependencies().getAsJsonObject("worldBaseline");
        if(world!=null)environment.add("world",world.get("revision"));
        var predicate=fact.deepCopy();
        predicate.remove("id");
        return Scenario.identity("unknown",obj("profile",bp.profileId(),"target",plan.target(),
                "parts",bp.parts(),"mounts",plan.mounts(),"dimensions",site.get("dimensions"),
                "seed",site.get("seed"),"environment",environment,"fact",predicate));
    }

    /** Run on each native site snapshot, including the final one after observing all requested intervals. */
    public static void annotate(Blueprint bp,Scenario plan,JsonObject site) {
        if(!site.has("unknown"))return;
        var facts=site.getAsJsonArray("unknown").deepCopy();
        var available=new TreeSet<String>();
        for(var item:facts) {
            var fact=item.getAsJsonObject();
            String id=reference(bp,plan,site,fact);
            fact.addProperty("id",id);
            available.add(id);
        }
        site.add("unknown",facts);
        if(!plan.conditions().has("assumptions"))return;
        var requested=plan.conditions().getAsJsonArray("assumptions");
        var applied=new TreeSet<String>();
        var unmatched=new TreeSet<String>();
        for(var item:requested) {
            var id=item.getAsString();
            if(available.contains(id))applied.add(id);else unmatched.add(id);
        }
        var remaining=new TreeSet<>(available);
        remaining.removeAll(applied);
        String status=site.get("status").getAsString();
        if("UNKNOWN".equals(status) && !applied.isEmpty() && remaining.isEmpty())status="PASS";
        var result=obj("status",status,"applied",applied,"unmatched",unmatched,"remaining",remaining);
        result.addProperty("id",Scenario.identity("site-case",obj("original",site.get("status"),
                "requested",requested,"result",result)));
        site.add("assumptions",requested.deepCopy());
        site.add("assumptionCase",result);
    }

    /** A copied result from a different mount, world, predicate or observation range cannot authorize a fact. */
    public static String status(Blueprint bp,Scenario plan,JsonObject site) {
        String original=site.get("status").getAsString();
        if(!original.equals("UNKNOWN") || !plan.conditions().has("assumptions") || !site.has("assumptionCase"))
            return original;
        var recomputed=site.deepCopy();
        annotate(bp,plan,recomputed);
        if(!Objects.equals(recomputed.get("unknown"),site.get("unknown"))
                || !Objects.equals(recomputed.get("assumptionCase"),site.get("assumptionCase"))
                || !Objects.equals(recomputed.get("assumptions"),site.get("assumptions")))return original;
        return recomputed.getAsJsonObject("assumptionCase").get("status").getAsString();
    }

    public static String verdict(Blueprint bp,Scenario plan,JsonObject raw) {
        var site=raw.getAsJsonObject("site");
        String status=status(bp,plan,site);
        if(!"PASS".equals(status) || !plan.conditions().has("assumptions") || plan.trials().size()==1)return status;
        var sites=raw.getAsJsonObject("sitesByTrial");
        for(var trial:plan.trials()) {
            if(sites==null || !sites.has(trial.id()))return "UNKNOWN";
            var single=status(bp,plan,sites.getAsJsonObject(trial.id()));
            if(!single.equals("PASS"))return single;
        }
        return status;
    }
}
