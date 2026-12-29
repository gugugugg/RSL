package dev.rsl.farm.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.CampfireBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The offline client GameTest runs without the smoke sprite atlas. Server campfire ticks remain active. */
@Mixin(CampfireBlockEntity.class)
abstract class FarmSmoke {
    @Inject(method = "particleTick", at = @At("HEAD"), cancellable = true)
    private static void farm$omitClientSmoke(Level level, BlockPos pos, BlockState state,
                                             CampfireBlockEntity campfire, CallbackInfo ci) {
        if (level.isClientSide() && "farm-client".equals(System.getProperty("rsl.mode"))) ci.cancel();
    }
}
