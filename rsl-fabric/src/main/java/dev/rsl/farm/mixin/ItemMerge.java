package dev.rsl.farm.mixin;

import dev.rsl.farm.TrialHistory;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ItemEntity.class)
abstract class ItemMerge {
    @Inject(method="tryToMerge",at=@At("HEAD"))
    private void rsl$merging(ItemEntity other,CallbackInfo ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.merge((ItemEntity)(Object)this,other,true);
    }
    @Inject(method="tryToMerge",at=@At("RETURN"))
    private void rsl$merged(ItemEntity other,CallbackInfo ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.merge((ItemEntity)(Object)this,other,false);
        else TrialHistory.transferred();
    }
    @Inject(method="playerTouch",at=@At(value="INVOKE",
            target="Lnet/minecraft/world/entity/player/Inventory;add(Lnet/minecraft/world/item/ItemStack;)Z"))
    private void rsl$beforePlayer(Player player,CallbackInfo ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.playerPickup((ItemEntity)(Object)this,player,true);
    }
    @Inject(method="playerTouch",at=@At("RETURN"))
    private void rsl$afterPlayer(Player player,CallbackInfo ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.playerPickup((ItemEntity)(Object)this,player,false);
    }
    @Inject(method="tick",at=@At(value="INVOKE",target="Lnet/minecraft/world/entity/item/ItemEntity;discard()V",ordinal=1))
    private void rsl$expired(CallbackInfo ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.lost((ItemEntity)(Object)this,"despawn","age");
    }
    @Inject(method="hurtServer",at=@At(value="INVOKE",target="Lnet/minecraft/world/entity/item/ItemEntity;discard()V"))
    private void rsl$destroyed(net.minecraft.server.level.ServerLevel level,net.minecraft.world.damagesource.DamageSource source,
            float amount,org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<Boolean> ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.lost((ItemEntity)(Object)this,"destroy",source.getMsgId());
    }
}
