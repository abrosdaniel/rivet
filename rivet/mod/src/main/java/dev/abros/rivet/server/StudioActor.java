package dev.abros.rivet.server;

import dev.abros.rivet.core.StudioPoint;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;

/** Deliberately limited to prepared pads in the same dimension and already loaded chunks. */
final class StudioActor {
    private StudioActor(){}

    static boolean move(ServerPlayer actor,StudioPoint target){
        if(actor==null || !ServerFeatures.currentPlayer(actor) || !AuthServer.authenticated(actor)
            || !actor.isAlive() || actor.isSpectator() || actor.isSleeping() || actor.isPassenger() || actor.isVehicle()
            || actor.isFallFlying() || actor.getAbilities().flying || !actor.onGround())return false;
        var level=actor.serverLevel();
        if(!level.dimension().location().toString().equals(target.dimension()))return false;
        var feet=BlockPos.containing(target.x(),target.y(),target.z());
        if(feet.getY()!=target.y() || target.x()!=feet.getX()+.5 || target.z()!=feet.getZ()+.5)return false;
        var box=actor.getBoundingBox().move(target.x()-actor.getX(),target.y()-actor.getY(),target.z()-actor.getZ());
        if(box.getXsize()>4 || box.getZsize()>4 || box.getYsize()>8 || box.minY<=level.getMinBuildHeight()
            || box.maxY>=level.getMaxBuildHeight() || !level.getWorldBorder().isWithinBounds(BlockPos.containing(box.minX,box.minY,box.minZ))
            || !level.getWorldBorder().isWithinBounds(BlockPos.containing(box.maxX,box.maxY,box.maxZ)))return false;
        int radius=Math.max(1,(int)Math.ceil(Math.max(box.getXsize(),box.getZsize())*.5));
        int height=Math.max(3,(int)Math.ceil(box.getYsize()));
        if(!level.hasChunksAt(feet.offset(-radius-1,-1,-radius-1),feet.offset(radius+1,height,radius+1)))return false;
        for(var pos:BlockPos.betweenClosed(feet.offset(-radius,-1,-radius),feet.offset(radius,height-1,radius))){
            var state=level.getBlockState(pos);
            if(pos.getY()<feet.getY()){
                if(!state.is(Blocks.STONE) && !state.is(Blocks.SMOOTH_STONE) && !state.is(Blocks.STONE_BRICKS))return false;
            }else if(!state.isAir())return false;
        }
        if(!level.noCollision(actor,box) || !level.getEntities(actor,box).isEmpty())return false;
        actor.teleportTo(target.x(),target.y(),target.z());
        return actor.serverLevel()==level && actor.distanceToSqr(target.x(),target.y(),target.z())<.01;
    }
}
