package dev.rsl.farm.mixin;

import dev.rsl.farm.FarmRun;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(NaturalSpawner.class)
abstract class SpawnPass {
    @Inject(method = "spawnForChunk", at = @At("HEAD"))
    private static void farm$start(ServerLevel level, LevelChunk chunk, NaturalSpawner.SpawnState state,
                                   java.util.List<MobCategory> categories, CallbackInfo ci) {
        FarmRun.spawnPass(level, chunk.getPos());
        dev.rsl.engine.NativeRun.spawnPass(level,chunk.getPos());
        dev.rsl.farm.TrialHistory.spawnPass(level,chunk.getPos());
    }

    @Inject(method = "spawnForChunk", at = @At("RETURN"))
    private static void farm$end(ServerLevel level, LevelChunk chunk, NaturalSpawner.SpawnState state,
                                 java.util.List<MobCategory> categories, CallbackInfo ci) {
        FarmRun.spawnPass(level, null);
        dev.rsl.engine.NativeRun.spawnPass(null,null);
        dev.rsl.farm.TrialHistory.spawnPass(level,null);
    }
}
