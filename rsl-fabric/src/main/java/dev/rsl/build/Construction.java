package dev.rsl.build;

import com.google.gson.JsonObject;
import dev.rsl.build.BuildLedger.*;
import dev.rsl.build.BuildPlan.*;
import dev.rsl.core.*;
import net.minecraft.world.level.block.Blocks;

import java.io.IOException;
import java.util.*;

import static dev.rsl.build.BuildSession.require;
import static dev.rsl.engine.NativeBlocks.blockPos;

final class Construction {
    private final BuildSession session;
    private final BuildSession.Plan plan;
    private final BuildLedger ledger;
    private final WorldSite site;
    private final PlacementActions actions;
    private final List<Integer> preserved = new ArrayList<>();
    private final List<JsonObject> settlement=new ArrayList<>();
    private int changed;

    Construction(BuildSession session) {
        this.session = session;
        plan = session.plan;
        site = session.site;
        ledger = session.ledger;
        actions = new PlacementActions(session);
    }

    JsonObject apply(int count, boolean undo) throws IOException {
        String right = undo ? "undo" : "build";
        require(session.any(right),"FORBIDDEN","Missing " + right + " permission");
        require(!plan.mode.equals("assist"),"ASSIST_ONLY","Use next, then interact in the world and check status");
        if (ledger.pending() != null) recover();
        if (undo) {
            var entries = new ArrayList<>(ledger.completed().values());
            var keep=new HashSet<Integer>();
            for (var entry : entries.reversed()) {
                Step s = session.step(entry.intent().step());
                if (!session.allowed(right,s.part()) || keep.contains(s.index()) || changed>=count) {
                    preserveDependencies(s,keep);
                    continue;
                }
                session.permission(right,s);
                session.occupancy.check(s);
                var now = observe(s,null);
                var escaped=s.fluid()?site.neighborFluid(s):new LinkedHashSet<String>();
                if(s.fluid()) {
                    escaped.removeAll(plan.priorFluid);
                    for(var declared:plan.design.steps()) if(declared.fluid()) escaped.remove(declared.location());
                }
                if (!now.equals(entry.actual()) || site.supportsExternalEdit(s) || !escaped.isEmpty()) {
                    preserved.add(s.index());
                    settlement.add(Json.obj("step",s.index(),"at",s.location(),"before",entry.actual(),"current",now,
                            "status",!escaped.isEmpty()?"FLUID_LEAK":s.kind()==Kind.SLOT?"CONTENTS_CHANGED":
                                    !now.equals(entry.actual())?"SITE_CHANGED":"SUPPORT_IN_USE",
                            "outside",escaped,"returned",0));
                    preserveDependencies(s,keep);
                    continue;
                }
                boolean adjust=s.physical() && entry.intent().before().has("id") &&
                        s.block().equals(entry.intent().before().get("id").getAsString()) && actions.adjustable(s);
                if (!session.creative() && !adjust && s.kind()!=Kind.SLOT && !s.fluid()) {
                    require(s.physical(),"RECOVER_MANUALLY","Retrieve the placed items before dismantling");
                    if (SurvivalMining.start(session,s,now,true)) return result("MINING");
                    changed++;
                } else execute(s,now,actions.undo(s,entry),true);
            }
            return result(!preserved.isEmpty() ? "PRESERVED_EDITS" : ledger.completed().isEmpty()?"UNDONE":"UNDO_PARTIAL");
        }
        for (var s:plan.design.steps()) if (s.travel()!=null && session.allowed(right,s.part())
                && site.level.dimension().identifier().toString().equals(s.dimension()))
            site.requireTravel(s);
        var hazard = plan.design.steps().stream().filter(Step::hazardous).findFirst();
        if (hazard.isPresent()) Rehearsal.opening(session,count);
        for (Step s : plan.design.steps()) {
            if (changed >= count) break;
            if (!session.allowed(right,s.part())) continue;
            UUID assigned = plan.claims.get(s.index());
            if (assigned != null && !assigned.equals(session.actor)) continue;
            if (!site.level.dimension().identifier().toString().equals(s.dimension())) continue;
            JsonObject observed = observe(s,null);
            String difference = site.difference(s,observed);
            if (s.physical() && observed.has("blockEntity") && s.block().equals(observed.get("id").getAsString())) {
                var conflicts=new com.google.gson.JsonArray();
                site.migrations(s,observed,conflicts,new ArrayDeque<>());
                require(conflicts.isEmpty(),"MIGRATE","Resolve inventory differences at "+s.location()+" before powering the machine");
            }
            if (difference.equals("MATCH")) continue;
            session.permission(right,s);
            session.occupancy.check(s);
            require(!ledger.completed().containsKey(s.index()),"SITE_CHANGED","Already settled step " + s.index());
            require(!difference.equals("UNKNOWN"),"UNAVAILABLE","Check access at " + s.location());
            if (s.kind() == Kind.RESERVE) throw new BuildSession.Pause("RESERVED","Obstruction at " + s.location());
            if (s.kind() == Kind.ENTITY)
                require(difference.equals("MISSING"),difference,"Existing entity requires an explicit binding");
            else if (s.kind() == Kind.REMOVE_TEMP) {
                var source = ledger.completed().values().stream().filter(e -> e.intent().location().equals(s.location())
                        && session.step(e.intent().step()).kind() == Kind.TEMP).findFirst();
                require(source.isPresent() && source.get().actual().equals(observed),"SITE_CHANGED","Not our temporary support");
            } else {
                var previous = plan.initial.get(s.index());
                JsonObject primary = observed.deepCopy();
                primary.remove("partner");
                boolean freshSlot = s.kind() == Kind.SLOT && previous != null && previous.has("waiting")
                        && primary.has("stack") && primary.getAsJsonObject("stack").isEmpty();
                require(freshSlot || primary.equals(previous),"SITE_CHANGED","Recheck step " + s.index() + " before continuing");
                if (s.kind() == Kind.SLOT)
                    require(difference.equals("MISSING") || difference.equals("SHORT"),difference,"Migrate the contents of " + s.location());
                else if (!difference.equals("MISSING") && !actions.adjustable(s)) {
                    require(plan.clear.contains(s.index()),"CLEAR_REQUIRED","Approve step " + s.index());
                    require(!primary.has("blockEntity"),"MIGRATE","Move the existing inventory first");
                    if (!session.creative() && s.kind() != Kind.CLEAR)
                        throw new BuildSession.Pause("CLEAR_MANUALLY","Mine the obstruction then refresh the plan");
                }
            }
            if (s.partner() != null) {
                var mate = session.partner(s);
                session.permission(right,mate);
                require(s.cost() > 0 && observed.get("partner").equals(WorldSite.block(Blocks.AIR.defaultBlockState()))
                        && observed.get("partner").equals(plan.initial.get(mate.index())), "PAIR_CONFLICT",s.location());
            }
            if (s.kind()==Kind.SLOT && s.block().equals("minecraft:hopper"))
                require(site.locked(s),"LOCK_HOPPER","Lock hopper before filling "+s.location());
            site.requireDependencies(s);
            if (hazard.isPresent()) Rehearsal.before(session,s);
            if (!session.creative() && (s.kind() == Kind.CLEAR || s.kind() == Kind.REMOVE_TEMP)) {
                if (SurvivalMining.start(session,s,observed,false)) return result("MINING");
                changed++;
            } else execute(s,observed,actions.prepare(s,observed),false);
        }
        return result("APPLIED");
    }

    private JsonObject result(String status) throws IOException {
        JsonObject reply = session.any("view") ? session.summary(status) : session.base(status);
        reply.addProperty("changed",changed);
        reply.add("preserved",Json.GSON.toJsonTree(preserved));
        if(!settlement.isEmpty())reply.add("undoReceipt",Json.GSON.toJsonTree(settlement));
        if (status.equals("APPLIED") && reply.has("diff") && reply.getAsJsonArray("diff").isEmpty()
                && !reply.has("migrations") && reply.getAsJsonArray("issues").isEmpty()) {
            if (plan.design.mounts().keySet().stream().anyMatch(part->!session.allowed("view",part))) {
                reply.addProperty("status","PART_COMPLETE");
                return reply;
            }
            reply.addProperty("status","COMPLETE");
            if (Rehearsal.record(session)) {
                reply.addProperty("rehearsal",true);
                reply.add("rehearsalStatus",Rehearsal.status(session));
            }
        }
        return reply;
    }

    private void preserveDependencies(Step step,Set<Integer> keep) {
        if (step.data().has("dependsOn")) for (var e:step.data().getAsJsonArray("dependsOn")) keep.add(e.getAsInt());
        if (step.partner()!=null && step.cost()>0) preserveDependencies(session.partner(step),keep);
    }

    private JsonObject observe(Step step, JsonObject expected) {
        JsonObject now = site.inspect(step);
        if (step.kind() == Kind.ENTITY && expected != null && expected.has("uuid")) {
            var entity = site.entity(step,UUID.fromString(expected.get("uuid").getAsString()));
            if (entity != null) now = site.describe(step,entity);
        }
        if (step.partner() != null && step.cost() > 0) now.add("partner",site.inspect(session.partner(step)));
        return now;
    }

    private void recover() throws IOException {
        Intent intent = ledger.pending().intent();
        require(intent.actor().equals(session.actor.toString()),"RECONCILE","The original player must reconcile the step");
        require(intent.planRevision() == plan.planRevision && intent.placementId().equals(plan.placementId),
                "STALE_REVISION","Outstanding intent belongs to a different plan");
        Step s = session.step(intent.step());
        session.permission(intent.action().equals("UNDO") ? "undo" : "build",s);
        require(!SurvivalMining.active(session),"MINING","Wait for the current mining action");
        var actual = observe(s,intent.expected());
        var inventory = Stock.reread(site,s,intent.inventory());
        var decision = BuildLedger.recover(intent,actual,inventory);
        if (decision == Decision.RECONCILE && ledger.pending().decision()!=Decision.RECONCILE)
            ledger.finish(actual,inventory,decision,"INTERRUPTED");
        require(decision != Decision.RECONCILE && ledger.pending().decision()!=Decision.RECONCILE,"RECONCILE",
                "Compare journal, site and inventory at step " + s.index()+" with status "+plan.placementId);
        ledger.finish(actual,inventory,decision,"RECOVERED");
        if (decision==Decision.SKIP && plan.claims.containsKey(s.index())) { session.release(s); session.save(); }
    }

    JsonObject inspectPending() {
        var e=ledger.pending();
        var i=e.intent();
        var step=session.step(i.step());
        try {
            var live=observe(step,i.expected());
            var stock=Stock.reread(site,step,i.inventory());
            String state=evidence(i,live,stock);
            return Json.obj("sequence",e.sequence(),"step",i.step(),"action",i.action(),"state",state,
                    "siteBefore",i.before(),"siteExpected",i.expected(),"siteNow",live,
                    "stockBefore",i.inventory(),"stockExpected",i.expectedInventory(),"stockNow",stock,
                    "decision",e.decision(),"note",e.note());
        } catch (BuildSession.Pause pause) { return Json.obj("state","UNKNOWN","reason",pause.getMessage()); }
    }
    private static String evidence(Intent i,JsonObject live,JsonObject stock) {
        if (live.has("unknown")) return "UNKNOWN";
        if (live.equals(i.expected()) && stock.equals(i.expectedInventory())) return "COMPLETE";
        if (live.equals(i.before()) && stock.equals(i.inventory())) return "NOT_EXECUTED";
        if (live.equals(i.expected()) && stock.equals(i.inventory())) return "PLACED_ONLY";
        if (live.equals(i.before()) && stock.equals(i.expectedInventory())) return "DEBITED_ONLY";
        return "CONFLICT";
    }
    JsonObject settle(long sequence,String operation) throws IOException {
        var e=ledger.pending();
        require(e!=null && e.sequence()==sequence,"STALE_OPERATION","Read the latest pending record");
        var i=e.intent();
        require(i.actor().equals(session.actor.toString()) && i.planRevision()==plan.planRevision,
                "FORBIDDEN","Only the original player may reconcile this revision");
        var s=session.step(i.step());
        session.permission(i.action().equals("UNDO")?"undo":"build",s);
        require(!SurvivalMining.active(session),"MINING","Finish mining first");
        if (s.partner()!=null) session.permission("build",session.partner(s));
        var now=observe(s,i.expected());
        var stock=Stock.reread(site,s,i.inventory());
        var state=evidence(i,now,stock);
        if (operation.equals("confirm") && (state.equals("COMPLETE") || state.equals("NOT_EXECUTED"))) {
            ledger.finish(now,stock,state.equals("COMPLETE")?Decision.SKIP:Decision.RETRY,"CONFIRMED_"+state);
        } else {
            require(!session.creative() && i.action().equals("APPLY") && i.inventory().has("slot"),
                    "RECONCILE","Restore both sides before confirming");
            if (operation.equals("debit") && state.equals("PLACED_ONLY")) {
                Stock.restore(site,s,i.inventory()).debit();
            } else if (operation.equals("place") && state.equals("DEBITED_ONLY")) {
                if (s.travel()!=null) site.requireTravel(s);
                site.requireDependencies(s);
                actions.fulfilPaid(s,i);
            } else throw new BuildSession.Pause("RECONCILE","Requested operation does not match the evidence "+state);
            var actual=observe(s,i.expected());
            var balance=Stock.reread(site,s,i.inventory());
            require(BuildLedger.recover(i,actual,balance)==Decision.SKIP,"RECONCILE","Check both sides after correction");
            ledger.finish(actual,balance,Decision.SKIP,"SETTLED_"+state);
        }
        session.release(s);
        session.save();
        var report=result("SETTLED");
        report.addProperty("corrected",state);
        return report;
    }

    private void execute(Step step, JsonObject before, PlacementActions.Action action, boolean undo) throws IOException {
        var stock = action.stock();
        var empty = new JsonObject();
        JsonObject expected = action.target().deepCopy();
        if (!undo && step.partner() != null) {
            Step mate = session.partner(step);
            expected.add("partner",WorldSite.block(mate.block(),mate.state()));
        }
        var intent = new Intent(plan.placementId,plan.planRevision,step.index(),session.actor.toString(),plan.mode,
                undo ? "UNDO" : "APPLY",step.location(),before,expected,
                stock == null ? empty : stock.snapshot(0),stock == null ? empty : stock.snapshot(action.spend()));
        ledger.begin(intent);
        RuntimeException failure = null;
        try { action.execute().run(); }
        catch (RuntimeException e) { failure = e; }
        JsonObject actual = observe(step,expected);
        if (undo && step.kind() == Kind.ENTITY && actual.has("missingBinding")) actual = empty;
        JsonObject inventory = stock == null ? empty : stock.snapshot(0);
        Decision decision = BuildLedger.recover(intent,actual,inventory);
        if (failure == null && !undo && decision == Decision.RECONCILE && actual.has("blockEntity")
                && site.difference(step,actual).equals("MATCH") && inventory.equals(intent.expectedInventory()))
            decision = Decision.SKIP;
        ledger.finish(actual,inventory,decision,failure == null ? "OBSERVED" : failure.toString());
        if(undo && decision==Decision.SKIP)settlement.add(Json.obj("step",step.index(),"at",step.location(),
                "status",action.spend()<0?"RECOVERED":"RESTORED","target",actual,
                "beforeInventory",intent.inventory(),"afterInventory",inventory));
        if (decision==Decision.SKIP && plan.claims.containsKey(step.index())) { session.release(step); session.save(); }
        require(decision != Decision.RECONCILE,"RECONCILE","Partial change at step " + step.index() + " " + actual);
        if (failure != null) throw failure;
        require(decision == Decision.SKIP,"NO_CHANGE","Game rejected step " + step.index());
        changed++;
    }
}
