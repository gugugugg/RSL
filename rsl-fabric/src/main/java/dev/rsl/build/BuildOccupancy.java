package dev.rsl.build;

import com.google.gson.*;
import dev.rsl.build.BuildPlan.*;
import dev.rsl.core.Json;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.build.BuildSession.require;

/** Rebuild the live allocation map from this world's plans and pending journal records.
 * Commands run serially on the server thread. No second, separately saved counter can drift. */
final class BuildOccupancy {
    private final BuildSession session;
    private record Hold(String deployment, int group, UUID actor, boolean pending, int count) {}
    private final Map<String,List<Hold>> holds=new HashMap<>();
    private final Map<String,List<Hold>> cells=new HashMap<>();

    BuildOccupancy(BuildSession session) throws IOException {
        this.session=session;
        var root=session.directory.getParent();
        if (root==null || !Files.isDirectory(root)) return;
        try (var stream=Files.list(root)) {
            for (var folder:stream.filter(Files::isDirectory).toList()) {
                if (folder.equals(session.directory) || !Files.isRegularFile(folder.resolve("plan.json"))) continue;
                var plan=Json.read(folder.resolve("plan.json"),BuildSession.Plan.class);
                if (plan.archived) continue;
                var tail=BuildLedger.last(folder.resolve("ledger"));
                if (tail!=null && (tail.decision()==null || tail.decision()==BuildLedger.Decision.RECONCILE)) {
                    var intent=tail.intent();
                    var s=plan.design.steps().get(intent.step()-1);
                    add(plan,s,UUID.fromString(intent.actor()),intent.inventory(),true);
                }
                for (var claim:plan.claims.entrySet()) {
                    var s=plan.design.steps().get(claim.getKey()-1);
                    if (group(s)==s.index()) add(plan,s,claim.getValue(),plan.reserved.get(s.index()),false);
                }
            }
        }
    }
    static int group(Step s) { return s.data().has("group") ? s.data().get("group").getAsInt() : s.index(); }
    static String address(BuildSession.Plan plan, UUID actor, boolean supply, int slot) {
        return (supply ? plan.supply.dimension()+"@"+plan.supply.pos().key() : "player/"+actor)+"/"+slot;
    }
    private static Set<String> targets(Step s) {
        var result=new HashSet<String>();
        result.add(s.location());
        if (s.partner()!=null) result.add(s.dimension()+"@"+s.partner().key());
        if (s.travel()!=null) result.add(s.dimension()+"@"+s.travel().key());
        return result;
    }
    private void add(BuildSession.Plan plan,Step step,UUID actor,JsonObject stock,boolean pending) {
        var mark=new Hold(plan.placementId,group(step),actor,pending,0);
        for (String target:targets(step)) cells.computeIfAbsent(target,k->new ArrayList<>()).add(mark);
        if (stock==null || !stock.has("slot")) return;
        for (JsonObject row:Stock.rows(stock)) {
            boolean supply=row.get("supply").getAsBoolean();
            int slot=row.get("slot").getAsInt();
            String key=address(plan,actor,supply,slot);
            int quantity=row.has("take")?row.get("take").getAsInt():step.cost();
            holds.computeIfAbsent(key,k->new ArrayList<>()).add(new Hold(plan.placementId,group(step),actor,pending,quantity));
        }
    }
    void check(Step s) {
        for (String address:targets(s)) {
            var list=cells.getOrDefault(address,List.of());
            if (!list.isEmpty()) {
                var owner=list.getFirst();
                throw new BuildSession.Pause(owner.pending?"RECONCILE":"ALREADY_CLAIMED","Target "+address+" reserved by "+owner.deployment+" group "+owner.group);
            }
            if (s.kind()==Kind.SLOT)
                require(!holds.containsKey(address+"/"+s.slot()),"RECONCILE","Stock source in use at "+address);
            if (s.physical() || s.kind()==Kind.CLEAR || s.kind()==Kind.REMOVE_TEMP)
                require(holds.keySet().stream().noneMatch(k->k.startsWith(address+"/")),"RECONCILE","Reserved container at "+address);
        }
    }
    int available(Step s, boolean supply, int slot, int actual) {
        var plan=session.plan;
        String key=address(plan,session.actor,supply,slot);
        if (supply && cells.containsKey(plan.supply.dimension()+"@"+plan.supply.pos().key())) return 0;
        int held=0;
        for (var row:holds.getOrDefault(key,List.of())) {
            if (row.pending) return 0;
            held+=row.count;
        }
        for (var e:plan.reserved.entrySet()) {
            var owner=plan.claims.get(e.getKey());
            if (owner==null || owner.equals(session.actor) && (s==null || group(s)==e.getKey())) continue;
            for (var row:Stock.rows(e.getValue())) {
                if (key.equals(address(plan,owner,row.get("supply").getAsBoolean(),row.get("slot").getAsInt())))
                    held+=row.get("take").getAsInt();
            }
        }
        return Math.max(0,actual-held);
    }
}
