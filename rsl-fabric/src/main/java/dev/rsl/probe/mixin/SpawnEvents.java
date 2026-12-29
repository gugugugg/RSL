package dev.rsl.probe.mixin;

import dev.rsl.probe.SpawnProbe;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerLevel.class)
abstract class SpawnEvents {
    @Inject(method = "addFreshEntity", at = @At("RETURN"))
    private void rsl$recordSpawn(Entity entity, CallbackInfoReturnable<Boolean> result) {
        if (result.getReturnValueZ()) SpawnProbe.added((ServerLevel) (Object) this, entity);
    }
}
