package dev.rsl.probe.mixin;

import dev.rsl.probe.SpawnProbe;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

@Mixin(LocalMobCapCalculator.class)
abstract class MobCapEvents {
    @Inject(method = "getPlayersNear", at = @At("RETURN"))
    private void rsl$recordPlayers(ChunkPos pos, CallbackInfoReturnable<List<ServerPlayer>> result) {
        SpawnProbe.players(pos, result.getReturnValue());
    }
}
