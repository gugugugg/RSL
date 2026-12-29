package dev.rsl.probe.mixin;

import dev.rsl.probe.SpawnProbe;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(NaturalSpawner.class)
abstract class SpawnWindow {
    @Inject(method = "spawnForChunk", at = @At("HEAD"))
    private static void rsl$start(ServerLevel level, LevelChunk chunk, NaturalSpawner.SpawnState state,
                                  List<MobCategory> categories, CallbackInfo ci) {
        SpawnProbe.begin(level, chunk.getPos(), categories);
    }

    @Inject(method = "spawnForChunk", at = @At("RETURN"))
    private static void rsl$end(ServerLevel level, LevelChunk chunk, NaturalSpawner.SpawnState state,
                                List<MobCategory> categories, CallbackInfo ci) {
        SpawnProbe.end(level);
    }
}
