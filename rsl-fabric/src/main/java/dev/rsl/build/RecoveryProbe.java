package dev.rsl.build;

import com.google.gson.*;
import dev.rsl.core.Json;
import dev.rsl.probe.ProbeMod;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.*;
import net.minecraft.world.Container;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.LevelResource;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.build.ConstructionProbe.*;

/** Two isolated server processes. Stop at a precisely selected journal boundary, then open that save. */
final class RecoveryProbe implements ProbeMod.Step {
    private final ServerLevel level;
    private final Path root,output;
    private final boolean restore,readOnly;
    private final JsonArray records=new JsonArray();

    RecoveryProbe(ServerLevel level,Path output,String operation) {
        this.level=level;
        this.output=output;
        this.restore=!operation.equals("interrupt");
        this.readOnly=operation.equals("reconnect");
        root=level.getServer().getWorldPath(LevelResource.ROOT).resolve("rsl/build");
        level.setChunkForced(7,6,true);
        level.getChunk(7,6);
    }
    static void check(boolean result,String text) {
        if (!result) throw new IllegalStateException(text);
    }
    @Override public boolean advance() throws Exception {
        if (!level.areEntitiesActuallyLoadedAndTicking(new net.minecraft.world.level.ChunkPos(6,6))
                || !level.areEntitiesActuallyLoadedAndTicking(new net.minecraft.world.level.ChunkPos(7,6))) return false;
        BuildMultiplayer.fixture(level,1);
        var other=player(level,new UUID(9172,17),"RslOther",new BlockPos(98,120,99),false);
        var owner=player(level,new UUID(9172,16),"RslOwner",new BlockPos(98,120,99),false);
        for (int n=0;n<5;n++) {
            int x=111;
            var at=new BlockPos(x,120,97+n*3);
            var box=at.east(2);
            for (var p:List.of(owner,other)) p.snapTo(x+.5,120,at.getZ()+2.5,180,0);
            boolean debit=n==0||n==4, place=n==1||n==2||n==4;
            if (!restore) interrupt(owner,other,at,box,debit,place,n==2);
            else resume(owner,other,at,box,debit,place,n==2);
        }
        Json.write(output.resolve("recovery.json"),Json.obj("role",readOnly?"RECONNECT":restore?"REOPEN":"INTERRUPT",
                "pid",ProcessHandle.current().pid(),"cases",records,"connections",0));
        return true;
    }
    String plan(ServerPlayer actor,BlockPos target,BlockPos box) {
        level.setBlockAndUpdate(target.below(),Blocks.STONE.defaultBlockState());
        var id=command(actor,"plan stone-1 "+target.getX()+" 120 "+target.getZ()+" survival","PLANNED").get("placementId").getAsString();
        command(actor,"supply "+id+" 1 "+box.getX()+" 120 "+box.getZ(),"REVISED");
        return id;
    }
    private static String state(boolean pay,boolean place,boolean conflict) {
        return conflict?"CONFLICT":pay&&place?"COMPLETE":pay?"DEBITED_ONLY":place?"PLACED_ONLY":"NOT_EXECUTED";
    }
    private void interrupt(ServerPlayer owner,ServerPlayer other,BlockPos at,BlockPos box,boolean pay,boolean place,boolean conflict) throws IOException {
        level.setBlockAndUpdate(box,Blocks.BARREL.defaultBlockState());
        var supply=(Container)level.getBlockEntity(box);
        supply.setItem(0,new ItemStack(Items.STONE,1));
        supply.setChanged();
        var id=plan(pay==place?other:owner,at,box);
        if (pay==place) for(var right:List.of("view","build","stock"))
            command(other,"grant "+id+" 2 "+owner.getUUID()+" "+right+" *","GRANTED");
        var rival=plan(other,at.east(),box);
        command(owner,"claim "+id+" 2 1","CLAIMED");
        command(other,"claim "+rival+" 2 1","MISSING_MATERIAL");
        var dir=root.resolve(id);
        var design=Json.read(dir.resolve("plan.json"),BuildSession.Plan.class);
        var session=new BuildSession(owner,dir,BuildMod.profile(level),design);
        var step=session.step(1);
        var before=session.site.inspect(step);
        var actions=new PlacementActions(session);
        var prepared=actions.prepare(step,before);
        var stock=prepared.stock();
        var intent=new BuildLedger.Intent(id,2,1,owner.getUUID().toString(),"survival","APPLY",
                step.location(),before,prepared.target(),stock.snapshot(0),stock.snapshot(prepared.spend()));
        session.ledger.begin(intent);
        // Stop at each durable boundary, leaving the intent pending across server processes.
        if (pay && place) prepared.execute().run();
        else if(pay) stock.debit();
        else if(place) actions.fulfilPaid(step,intent);
        check(supply.getItem(0).isEmpty()==pay && level.getBlockState(at).isAir()!=place,"Fault boundary not reached");
        if(conflict) level.setBlockAndUpdate(at,Blocks.GOLD_BLOCK.defaultBlockState());
        records.add(Json.obj("deployment",id,"competitor",rival,"step",step,"intent",intent,"world",session.site.inspect(step),
                "targetChunk",at.getX()>>4,"supplyChunk",box.getX()>>4,
                "stock",stock.snapshot(0),"state",state(pay,place,conflict)));
    }
    private void resume(ServerPlayer owner,ServerPlayer other,BlockPos at,BlockPos box,boolean pay,boolean place,boolean conflict) throws IOException {
        var supply=(Container)level.getBlockEntity(box);
        check(supply!=null && supply.getItem(0).isEmpty()==pay && level.getBlockState(at).isAir()!=place,"Wrong save");
        String id=null,rival=null;
        try (var dirs=Files.list(root)) {
            for (Path d:dirs.filter(p -> Files.isRegularFile(p.resolve("plan.json"))).toList()) {
                var design=Json.read(d.resolve("plan.json"),BuildSession.Plan.class);
                if (design.supply==null || !design.supply.pos().equals(dev.rsl.engine.NativeBlocks.pos(box))) continue;
                if (design.design.steps().getFirst().pos().equals(dev.rsl.engine.NativeBlocks.pos(at))) id=design.placementId;
                else rival=design.placementId;
            }
        }
        check(id!=null && rival!=null,"Missing original deployments");
        var state=state(pay,place,conflict);
        var pending=command(owner,"status "+id,"READY").getAsJsonObject("reconciliation");
        check(state.equals(pending.get("state").getAsString()),"Wrong observed reconciliation "+pending);
        command(other,"claim "+rival+" 2 1","MISSING_MATERIAL");
        if (pay==place) {
            var role=id+" 2 "+owner.getUUID()+" build *";
            command(other,"revoke "+role,"REVOKED");
            var blocked=command(owner,"resume "+id+" 2","FORBIDDEN");
            check(supply.getItem(0).isEmpty()==pay && level.getBlockState(at).isAir()!=place,"Revoked actor changed save");
            command(other,"grant "+role,"GRANTED");
            var row=Json.obj("deployment",id,"reconciliation",pending,"whileRevoked",blocked,"committed",false);
            if(!readOnly) {
                var once=command(owner,"resume "+id+" 2","COMPLETE");
                check(once.get("changed").getAsInt()==(place?0:1),"Reapplied a completed operation");
                command(other,"refresh "+id+" 2","REVISED");
                row.add("revisedWithoutGrant",command(owner,"resume "+id+" 3","FORBIDDEN"));
                for (var right:List.of("view","build","stock"))
                    command(other,"grant "+id+" 3 "+owner.getUUID()+" "+right+" *","GRANTED");
                var again=command(owner,"resume "+id+" 3","COMPLETE");
                var log=new BuildLedger(root.resolve(id).resolve("ledger"));
                check(again.get("changed").getAsInt()==0 && supply.isEmpty() && level.getBlockState(at).is(Blocks.STONE)
                        && log.completed().size()==1 && log.pending()==null,"Recovery not idempotent");
                row.add("changed",once.get("changed"));
                row.add("afterRevision",again.get("changed"));
                row.add("committed",Json.GSON.toJsonTree(log.completed()));
            }
            records.add(row);
            return;
        }
        command(owner,"resume "+id+" 2","RECONCILE");
        command(owner,"resume "+id+" 2","RECONCILE");
        if(readOnly) {
            check(supply.getItem(0).isEmpty()==pay && level.getBlockState(at).isAir()!=place,"Unsettled change");
            records.add(Json.obj("deployment",id,"reconciliation",pending,"repeatResume","RECONCILE",
                    "target",level.getBlockState(at).toString(),"stock",supply.getItem(0).getCount()));
            return;
        }
        String settle="settle "+id+" 2 "+pending.get("sequence").getAsLong()+" ";
        command(owner,settle+(pay?"debit":"place"),"RECONCILE");
        command(other,settle+"confirm","FORBIDDEN");
        check(supply.getItem(0).isEmpty()==pay && level.getBlockState(at).isAir()==pay,"Unauthorized replay");
        if (conflict) {
            command(owner,settle+"debit","RECONCILE");
            check(level.getBlockState(at).is(Blocks.GOLD_BLOCK) && supply.getItem(0).getCount()==1,"Conflict overwritten");
            // Restore the saved placement explicitly after the conflicting edit was adjudicated.
            level.setBlockAndUpdate(at,Blocks.STONE.defaultBlockState());
        }
        var fixed=command(owner,settle+(pay?"place":"debit"),"SETTLED");
        command(owner,settle+(pay?"place":"debit"),"STALE_OPERATION");
        var done=command(owner,"resume "+id+" 2","COMPLETE");
        var log=new BuildLedger(root.resolve(id).resolve("ledger"));
        var plan=Json.read(root.resolve(id).resolve("plan.json"),BuildSession.Plan.class);
        check(log.completed().size()==1 && log.pending()==null && plan.claims.isEmpty() && plan.reserved.isEmpty()
                && done.get("changed").getAsInt()==0 && level.getBlockState(at).is(Blocks.STONE)
                && supply.getItem(0).isEmpty() && owner.getInventory().isEmpty(),"Settlement did not balance");
        command(owner,"refresh "+id+" 2","REVISED");
        var revised=command(owner,"resume "+id+" 3","COMPLETE");
        check(revised.get("changed").getAsInt()==0 && supply.getItem(0).isEmpty(),"Revision replayed a settled action");
        records.add(Json.obj("deployment",id,"competitor",rival,"reconciliation",pending,"repeatResume","RECONCILE",
                "targetChunk",at.getX()>>4,"supplyChunk",box.getX()>>4,"manualRestorationAfterConflict",conflict,
                "afterRevision",revised.get("changed"),
                "competitorClaim","MISSING_MATERIAL","wrongSide","RECONCILE","otherPlayer","FORBIDDEN",
                "repeatSettlement","STALE_OPERATION","corrected",fixed.get("corrected"),"applyAfter",done.get("changed"),
                "target",level.getBlockState(at).toString(),"stock",0,"committed",log.completed()));
    }
}
