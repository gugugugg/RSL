package dev.rsl.build;

import com.google.gson.JsonObject;
import dev.rsl.build.BuildLedger.*;
import dev.rsl.build.BuildPlan.Step;
import dev.rsl.core.Json;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.block.Blocks;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.*;

import static dev.rsl.build.BuildSession.require;
import static dev.rsl.engine.NativeBlocks.blockPos;

/** Start and stop ordinary mining on different ticks. Drops remain in the game. */
final class SurvivalMining {
    private static final Map<UUID,SurvivalMining> jobs = new HashMap<>();
    final BuildSession session;
    final Direction face;
    final Step step;
    final Stock tool;
    final Runnable checkSession;
    final int started;
    final Map<UUID,JsonObject> beforeDrops;

    private SurvivalMining(BuildSession session, Step step, Direction face) {
        this.session = session;
        this.step = step;
        this.face = face;
        this.tool = Stock.held(session.site);
        this.checkSession = GameBridge.continuation(session.player,session.plan);
        this.started = session.site.level.getServer().getTickCount();
        this.beforeDrops = drops();
    }

    private Map<UUID,JsonObject> drops() {
        var result=new LinkedHashMap<UUID,JsonObject>();
        var zone=new net.minecraft.world.phys.AABB(blockPos(step.pos())).inflate(2);
        for (var e:session.site.level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,zone))
            result.put(e.getUUID(),session.site.stack(e.getItem()));
        return result;
    }

    static boolean active(BuildSession s) { return jobs.containsKey(s.actor); }
    static boolean activePlayer(net.minecraft.server.level.ServerPlayer player) { return jobs.containsKey(player.getUUID()); }

    static boolean start(BuildSession s, Step step, JsonObject before, boolean undo) throws IOException {
        require(!active(s),"MINING","Finish the current block");
        require(step.partner() == null,"RECOVER_MANUALLY","Dismantle the paired structure together");
        var hit = s.site.face(step,true);
        require(hit != null,"MOVE_CLOSER",step.location());
        var job = new SurvivalMining(s,step,hit.getDirection());
        require(job.speed() > 0,"UNOBTAINABLE","Cannot mine " + step.location());
        s.ledger.begin(new Intent(s.plan.placementId,s.plan.planRevision,step.index(),s.actor.toString(),s.plan.mode,
                undo ? "UNDO" : "APPLY",step.location(),before,WorldSite.block(Blocks.AIR.defaultBlockState()),
                job.tool.snapshot(0),Json.obj("observeToolAfterMining",true)));
        job.send(Action.START_DESTROY_BLOCK);
        if (job.gone()) { job.finish(); return false; }
        jobs.put(s.actor,job);
        return true;
    }

    static void tick(MinecraftServer server) {
        for (var it = jobs.values().iterator(); it.hasNext();) {
            var job = it.next();
            if (job.session.site.level.getServer() != server) continue;
            try {
                if (job.advance(server)) it.remove();
            } catch (Exception problem) {
                it.remove();
                job.send(Action.ABORT_DESTROY_BLOCK);
                LoggerFactory.getLogger("RSL").warn("Stopped mining at {}: {}",job.step.location(),problem.toString());
            }
        }
    }

    private float speed() {
        var at = blockPos(step.pos());
        return session.site.level.getBlockState(at).getDestroyProgress(session.player,session.site.level,at);
    }
    private boolean gone() { return session.site.level.getBlockState(blockPos(step.pos())).isAir(); }
    private void send(Action action) {
        session.player.gameMode.handleBlockBreakAction(blockPos(step.pos()),action,face,session.site.level.getMaxY(),0);
    }
    private boolean advance(MinecraftServer server) throws IOException {
        checkSession.run();
        var intent = session.ledger.pending().intent();
        var now = Json.read(session.directory.resolve("plan.json"),BuildSession.Plan.class);
        require(!session.player.isRemoved() && session.player.level() == session.site.level &&
                !now.archived && now.planRevision == intent.planRevision(),"STALE_REVISION","Plan changed");
        String right = intent.action().equals("UNDO") ? "undo" : "build";
        session.plan.grants = now.grants;
        session.permission(right,step);
        require(intent.inventory().equals(tool.snapshot(0)) && session.site.face(step,true) != null
                && intent.before().equals(session.site.inspect(step)),"SITE_CHANGED","Tool, target or reach has changed");
        if ((server.getTickCount() - started) * speed() < 1.0f) return false;
        send(Action.STOP_DESTROY_BLOCK);
        finish();
        return true;
    }
    private void finish() throws IOException {
        var now = session.site.inspect(step);
        var inventory = tool.snapshot(0);
        var decision = gone() ? Decision.SKIP : BuildLedger.recover(session.ledger.pending().intent(),now,inventory);
        if (decision==Decision.SKIP) {
            var after=drops();
            inventory.add("recovery",Json.obj("action","SURVIVAL_MINING","beforeDrops",beforeDrops,"afterDrops",after,
                    "ticks",session.site.level.getServer().getTickCount()-started,
                    "toolBefore",session.ledger.pending().intent().inventory().get("held"),"toolAfter",inventory.get("held"),
                    "return",after.equals(beforeDrops)?"NO_OBSERVED_DROPS":"WORLD_DROPS"));
        }
        session.ledger.finish(now,inventory,decision,"SURVIVAL_MINING");
        if (decision==Decision.SKIP && session.plan.claims.containsKey(step.index())) {
            var latest=Json.read(session.directory.resolve("plan.json"),BuildSession.Plan.class);
            latest.claims.remove(step.index());
            latest.reserved.remove(step.index());
            BuildLedger.write(session.directory.resolve("plan.json"),latest);
        }
    }
}
