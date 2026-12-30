package dev.rsl.farm.mixin;

import dev.rsl.engine.NativeRun;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.ProfilerFiller;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerChunkCache.class)
abstract class SpawnSelection {
    @Shadow @Final private ServerLevel level;

    @Inject(method="tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;)V",at=@At(value="INVOKE",
            target="Lnet/minecraft/server/level/ChunkMap;collectSpawningChunks(Ljava/util/List;)V"))
    private void farm$beforeSelection(ProfilerFiller profiler,CallbackInfo ci) {
        NativeRun.spawnSelection(level,false);
    }

    @Inject(method="tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;)V",at=@At("RETURN"))
    private void farm$afterSelection(ProfilerFiller profiler,CallbackInfo ci) {
        NativeRun.spawnSelection(level,true);
    }
}
