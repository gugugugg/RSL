package dev.rsl.farm.mixin;

import dev.rsl.engine.NativeRun;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LocalMobCapCalculator.class)
abstract class SpawnDecision {
    // The loop may stop at its first eligible player. Membership of getPlayersNear is insufficient.
    @ModifyVariable(method="canSpawn",at=@At("STORE"),ordinal=0)
    private ServerPlayer farm$consulted(ServerPlayer player,MobCategory category,ChunkPos pos) {
        NativeRun.spawnDecision(pos,player,category);
        return player;
    }

    @Inject(method="canSpawn",at=@At("RETURN"))
    private void farm$decision(MobCategory category,ChunkPos pos,CallbackInfoReturnable<Boolean> ci) {
        NativeRun.spawnCap(pos,category,ci.getReturnValue());
    }
}
