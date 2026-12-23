package dev.abros.rivet.mixin;

import dev.abros.rivet.server.StudioTerrain;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(targets="net.minecraft.server.level.ChunkMap$TrackedEntity")
abstract class StudioTrackingMixin {
    @Shadow @Final private Entity entity;

    // Keep vanilla's single seenBy set and its initial pairing and removal packets.
    @ModifyVariable(method="updatePlayer",at=@At("STORE"),ordinal=0)
    private boolean rivet$cameraVisibility(boolean normal,ServerPlayer viewer){
        return normal || StudioTerrain.tracks(viewer,entity);
    }
}
