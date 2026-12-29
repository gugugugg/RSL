package dev.rsl.farm.mixin;

import dev.rsl.farm.FarmRun;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LocalMobCapCalculator.class)
abstract class CapPlayers {
    @Inject(method = "getPlayersNear", at = @At("RETURN"))
    private void farm$players(ChunkPos pos, CallbackInfoReturnable<java.util.List<ServerPlayer>> ci) {
        FarmRun.nearby(pos, ci.getReturnValue());
        dev.rsl.engine.NativeRun.spawnPlayers(pos,ci.getReturnValue());
    }
}
