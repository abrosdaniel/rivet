package dev.abros.rivet.mixin;

import dev.abros.rivet.client.StudioCamera;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Vanilla centres its section grid on the player even when culling from a detached camera.
 * Feed setupRender the Studio view origin. Vanilla moves the grid back on the next normal frame. */
@Mixin(LevelRenderer.class)
abstract class StudioViewAreaMixin {
    @ModifyVariable(method="setupRender",at=@At("STORE"),ordinal=0,require=1)
    private double rivet$viewX(double player,Camera camera){
        return camera instanceof StudioCamera.View view && view.rivet$studioView()?camera.getPosition().x:player;
    }

    @ModifyVariable(method="setupRender",at=@At("STORE"),ordinal=1,require=1)
    private double rivet$viewY(double player,Camera camera){
        return camera instanceof StudioCamera.View view && view.rivet$studioView()?camera.getPosition().y:player;
    }

    @ModifyVariable(method="setupRender",at=@At("STORE"),ordinal=2,require=1)
    private double rivet$viewZ(double player,Camera camera){
        return camera instanceof StudioCamera.View view && view.rivet$studioView()?camera.getPosition().z:player;
    }
}
