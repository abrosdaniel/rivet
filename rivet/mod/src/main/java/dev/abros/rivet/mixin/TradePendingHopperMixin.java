package dev.abros.rivet.mixin;

import dev.abros.rivet.server.ServerTrades;
import net.minecraft.world.Container;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(HopperBlockEntity.class)
public abstract class TradePendingHopperMixin {
    @Inject(method = "addItem(Lnet/minecraft/world/Container;Lnet/minecraft/world/entity/item/ItemEntity;)Z",
            at = @At("HEAD"), cancellable = true)
    private static void rivet$holdPendingPickup(Container destination, ItemEntity item,
                                               CallbackInfoReturnable<Boolean> callback) {
        if (ServerTrades.pendingDrop(item)) callback.setReturnValue(false);
    }
}
