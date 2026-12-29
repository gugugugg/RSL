package dev.rsl.farm;

import dev.rsl.core.BlueprintIO;
import dev.rsl.engine.NativeBlocks;
import dev.rsl.profile.TargetProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.phys.AABB;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

final class FarmSite {
    final ServerLevel level;
    final ChunkPos center;
    final BlockPos origin;
    final AABB volume;
    final Map<BlockPos, BlockState> cells = new LinkedHashMap<>();
    final Map<String, Container> collectors = new LinkedHashMap<>();
    final String candidateId, designId, profileId;
    Container output, mix, mixOut, filter;

    FarmSite(ServerLevel level, Path input) throws IOException {
        this.level = level;
        center = choose(level.getSeed());
        origin = new BlockPos(center.x() * 16, 6, center.z() * 16);
        volume = new AABB(origin.getX(), origin.getY(), origin.getZ(),
                origin.getX()+16, origin.getY()+14, origin.getZ()+16);
        var profile = TargetProfile.read(input.resolve("profile.json"));
        profileId = profile.id();
        var bp = BlueprintIO.read(input.resolve("candidate.rsbp"));
        if (!profile.id().equals(bp.profileId()) || !profile.minecraft().equals(level.getServer().getServerVersion()))
            throw new IOException("Farm target profile mismatch");
        if (bp.parts().size() != 1 || !bp.parts().getFirst().dimension().equals(level.dimension().identifier().toString()))
            throw new IOException("Expected one farm in " + level.dimension().identifier());
        candidateId = bp.candidateId();
        designId = bp.designId();
        for (var cell : bp.cells()) {
            var p = cell.pos().sub(bp.parts().getFirst().anchor());
            if (cell.material()) cells.put(at(p.x(), p.y(), p.z()), NativeBlocks.decode(cell));
        }
        for (int x = center.x()-5; x <= center.x()+5; x++) {
            for (int z = center.z()-5; z <= center.z()+5; z++) {
                level.setChunkForced(x,z,true);
                level.getChunk(x,z);
            }
        }
    }

    private static ChunkPos choose(long seed) {
        for (int x = 15; x <= 25; x++) {
            for (int z = 15; z <= 25; z++) {
                if (WorldgenRandom.seedSlimeChunk(x,z,seed,987234911L).nextInt(10) == 0) return new ChunkPos(x,z);
            }
        }
        throw new IllegalArgumentException("No slime chunk in the declared test area");
    }

    BlockPos at(int x, int y, int z) { return origin.offset(x,y,z); }

    private Container container(BlockPos p) {
        if (level.getBlockEntity(p) instanceof Container c) return c;
        throw new IllegalStateException("Missing farm inventory at " + p);
    }

    void install(boolean leak) {
        for (var entry : cells.entrySet()) {
            var p = entry.getKey();
            if (!level.getBlockState(p).isAir()) throw new IllegalStateException("Farm obstruction at " + p);
            level.setBlockAndUpdate(p, entry.getValue());
        }
        cells.forEach((p, expected) -> {
            var actual = level.getBlockState(p);
            if (!actual.equals(expected)) throw new IllegalStateException("Installation mismatch at " + p
                    + ": expected " + expected + ", got " + actual);
        });
        if (leak) {
            // External fault injection. The reference feed on the east side remains operational.
            for (int x = 1; x <= 6; x++) for (int z = 1; z <= 14; z++)
                level.setBlockAndUpdate(at(x,-1,z), Blocks.REDSTONE_BLOCK.defaultBlockState());
        }
        for (int x = 1; x <= 14; x++) for (int z = 1; z <= 14; z++) {
            if (x != 14 || z != 14) collectors.put(x + "," + z, container(at(x,0,z)));
        }
        output = container(at(14,0,14));
        mix = container(at(16,1,2));
        mixOut = container(at(16,0,2));
        filter = container(at(16,1,5));
    }
}
