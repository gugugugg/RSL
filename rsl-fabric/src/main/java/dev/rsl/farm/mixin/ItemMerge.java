package dev.rsl.farm.mixin;

import dev.rsl.farm.TrialHistory;
import net.minecraft.world.entity.item.ItemEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ItemEntity.class)
abstract class ItemMerge {
    @Inject(method="tryToMerge",at=@At("RETURN"))
    private void rsl$merged(ItemEntity other,CallbackInfo ci) {
        TrialHistory.transferred();
    }
}
