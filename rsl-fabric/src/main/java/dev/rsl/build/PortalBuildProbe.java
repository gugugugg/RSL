package dev.rsl.build;

import dev.rsl.core.*;
import dev.rsl.probe.ProbeMod;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.*;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.*;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.storage.LevelResource;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.build.ConstructionProbe.*;
import static dev.rsl.engine.NativeBlocks.blockPos;

final class PortalBuildProbe implements ProbeMod.Step {
    private final ServerLevel home,away;
    private final Path output;
    private final Map<ServerLevel,List<ChunkPos>> loaded=new LinkedHashMap<>();
    private ServerPlayer owner,helper;
    private String deployment;
    private UUID subject;
    private int phase;

    PortalBuildProbe(ServerLevel level,Path output) {
        this.home=level;
        this.output=output;
        away=Objects.requireNonNull(home.getServer().getLevel(Level.NETHER));
        loaded.put(home,List.of(new ChunkPos(50,50)));
        loaded.put(away,List.of(new ChunkPos(9,9),new ChunkPos(6,6)));
        loaded.forEach((w,chunks)->chunks.forEach(c->{w.setChunkForced(c.x(),c.z(),true);w.getChunk(c.x(),c.z());}));
    }
    private BuildSession.Plan read() throws IOException {
        return Json.read(home.getServer().getWorldPath(LevelResource.ROOT).resolve("rsl/build/"+deployment+"/plan.json"),
                BuildSession.Plan.class);
    }
    private void grant() {
        command(owner,"grant "+deployment+" 1 "+helper.getUUID()+" view *","GRANTED");
        command(owner,"grant "+deployment+" 1 "+helper.getUUID()+" build receiver","GRANTED");
    }
    private void ignite(ServerLevel level,DeploymentLinks.Point contact) {
        var p=blockPos(contact.position());
        level.setBlockAndUpdate(p,BaseFireBlock.getState(level,p));
        if (!level.getBlockState(p).is(Blocks.NETHER_PORTAL)) throw new IllegalStateException("Inactive portal at "+p);
    }
    @Override public boolean advance() throws Exception {
        for(var row:loaded.entrySet()) for(var chunk:row.getValue())
            if(!row.getKey().areEntitiesActuallyLoadedAndTicking(chunk))return false;
        if (phase==0) {
            owner=player(home,UUID.randomUUID(),"RslSender",new BlockPos(809,148,811),true);
            helper=player(away,UUID.randomUUID(),"RslReceiver",new BlockPos(145,148,148),true);
            var plan=command(owner,"plan Relay - - - creative sender=804,148,804 receiver=145,148,145","PLANNED");
            deployment=plan.get("deploymentId").getAsString();
            grant();
            command(owner,"apply "+deployment+" 1 50","APPLIED");
            command(helper,"apply "+deployment+" 1 50","COMPLETE");
            var link=read().portalLinks.getFirst();
            ignite(home,link.from());
            ignite(away,link.to());
            phase=1;
            return false;
        }
        if (phase==1) {
            var bad=command(owner,"links "+deployment,"LINKS");
            Json.write(output.resolve("wrong-pair.json"),bad);
            if(!"MISPAIRED".equals(bad.getAsJsonArray("pairs").get(0).getAsJsonObject().get("status").getAsString()))
                throw new IllegalStateException("Expected visible mispair "+bad);
            command(owner,"watch "+deployment+" 1","MISPAIRED");
            String old=deployment;
            var original=read().portalLinks.getFirst();
            var revised=command(owner,"move "+deployment+" 1 receiver 100 148 100 +Y +X X","PLANNED");
            deployment=revised.get("deploymentId").getAsString();
            if(deployment.equals(old) || !revised.get("parentDeploymentId").getAsString().equals(old))
                throw new IllegalStateException("Deployment did not fork");
            command(owner,"apply "+old+" 1","STALE_PLACEMENT");
            grant();
            command(helper,"apply "+deployment+" 1 50","COMPLETE");
            var link=read().portalLinks.getFirst();
            ignite(away,link.to());
            if(!away.getBlockState(blockPos(original.to().position())).is(Blocks.NETHER_PORTAL))
                throw new IllegalStateException("Moved original installation");
            Json.write(output.resolve("revised.json"),revised);
            phase=2;
            return false;
        }
        if (phase==2) {
            var watch=command(owner,"watch "+deployment+" 1","LINKS");
            if(!"NOT_VERIFIED".equals(watch.get("transfer").getAsString())) throw new IllegalStateException("Inherited transfer");
            var position=read().portalLinks.getFirst().from().position();
            var item=new ItemEntity(home,position.x()+.5,position.y()+.5,position.z()+.5,new ItemStack(Items.EMERALD,3),0,0,0);
            subject=item.getUUID();
            if(!home.addFreshEntity(item)) throw new IllegalStateException("Could not send test payload");
            phase=3;
            return false;
        }
        if(away.getEntity(subject)==null) return false;
        if(phase++==3) return false;
        var observed=command(owner,"links "+deployment,"LINKS");
        Json.write(output.resolve("arrival.json"),observed);
        if(!"VERIFIED".equals(observed.get("transfer").getAsString()) || !subject.toString().equals(
                observed.getAsJsonArray("observations").get(0).getAsJsonObject().get("uuid").getAsString()))
            throw new IllegalStateException("Incomplete transfer "+observed);
        return true;
    }
}
