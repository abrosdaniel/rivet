package dev.abros.rivet.mixin;

import dev.abros.rivet.server.ServerTrades;
import java.util.UUID;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Entity.class)
public abstract class TradePendingEntityIdentityMixin {
    @Inject(method = "setUUID", at = @At("HEAD"))
    private void rivet$preservePendingIdentity(UUID id, CallbackInfo callback) {
        if ((Object) this instanceof ItemEntity drop && ServerTrades.pendingDrop(drop) && !id.equals(drop.getUUID())) {
            throw new IllegalStateException("Cannot replace the identity of a pending Trade drop");
        }
    }
}
