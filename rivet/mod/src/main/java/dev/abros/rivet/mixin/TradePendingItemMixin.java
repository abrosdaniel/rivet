package dev.abros.rivet.mixin;

import dev.abros.rivet.server.ServerTrades;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Only unresolved Trade handoffs pause. Committed world items retain native behavior. */
@Mixin(ItemEntity.class)
public abstract class TradePendingItemMixin {
    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void rivet$holdPendingTick(CallbackInfo callback) {
        if (ServerTrades.pendingDrop((ItemEntity) (Object) this)) callback.cancel();
    }

    @Inject(method = "playerTouch", at = @At("HEAD"), cancellable = true)
    private void rivet$holdPendingPickup(Player player, CallbackInfo callback) {
        if (ServerTrades.pendingDrop((ItemEntity) (Object) this)) callback.cancel();
    }

    @Inject(method = "isMergable", at = @At("HEAD"), cancellable = true)
    private void rivet$holdPendingMerge(CallbackInfoReturnable<Boolean> callback) {
        if (ServerTrades.pendingDrop((ItemEntity) (Object) this)) callback.setReturnValue(false);
    }

    @Inject(method = "hurt", at = @At("HEAD"), cancellable = true)
    private void rivet$holdPendingDamage(DamageSource source, float amount, CallbackInfoReturnable<Boolean> callback) {
        if (ServerTrades.pendingDrop((ItemEntity) (Object) this)) callback.setReturnValue(false);
    }
}
