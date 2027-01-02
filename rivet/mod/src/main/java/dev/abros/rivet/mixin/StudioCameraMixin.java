package dev.abros.rivet.mixin;

import dev.abros.rivet.client.StudioCamera;
import net.minecraft.client.Camera;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Camera.class)
abstract class StudioCameraMixin implements StudioCamera.View {
    @Unique private boolean rivet$active;
    @Override public boolean rivet$studioView(){return rivet$active;}
    @Shadow private boolean detached;
    @Shadow protected abstract void setPosition(double x,double y,double z);
    @Shadow protected abstract void setRotation(float yaw,float pitch,float roll);

    // Vanilla rebuilds the transform each frame. Never replace the player's camera entity.
    @Inject(method="setup",at=@At("TAIL"))
    private void rivet$studio(CallbackInfo ci) {
        var pose=StudioCamera.current((Camera)(Object)this);
        rivet$active=pose!=null;
        if(pose==null)return;
        // A new flight starts at eye height. Hide the camera entity until the lens clears its model.
        var entity=((Camera)(Object)this).getEntity();
        detached=entity==null || !entity.getBoundingBox().inflate(0.18).contains(pose.x(),pose.y(),pose.z());
        setPosition(pose.x(),pose.y(),pose.z());
        setRotation(pose.yaw(),pose.pitch(),pose.roll());
    }
}
