package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import dev.abros.rivet.network.SkinWire;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.blockentity.SkullBlockRenderer;
import net.minecraft.client.resources.PlayerSkin;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.component.ResolvableProfile;
import net.minecraft.world.level.block.SkullBlock;

/** Holds actual registered textures at the publication boundary; checks the real player/head/TAB consumers. */
final class AppearanceSnapshotContracts {
    @SuppressWarnings("unchecked")
    static void verify(ResourceLocation newSkin,ResourceLocation newCape)throws Exception {
        var mc=Minecraft.getInstance();var original=SkinClient.library.getAsJsonObject("profile").deepCopy();
        var old=mc.player.getSkin();String skinHash=hash(newSkin),capeHash=hash(newCape);
        var field=SkinClient.class.getDeclaredField("textures");field.setAccessible(true);
        var textures=(Map<String,ResourceLocation>)field.get(null);
        var desired=original.deepCopy();desired.addProperty("hash",skinHash);desired.addProperty("slim",false);desired.addProperty("capeHash",capeHash);desired.addProperty("capeHidden",false);
        try {
            textures.remove(skinHash);publish(desired);same(old,"new cape, pending skin");
            textures.remove("cape:"+capeHash);textures.put(skinHash,newSkin);same(old,"new skin/model, pending cape");
            textures.put("cape:"+capeHash,newCape);
            var complete=new PlayerSkin(newSkin,null,newCape,ResourceLocation.withDefaultNamespace("textures/entity/elytra.png"),PlayerSkin.Model.WIDE,false);
            same(complete,"complete new appearance");
            var vanilla=SkinClient.vanillaSkin(mc.player.getGameProfile());
            var hidden=original.deepCopy();hidden.addProperty("hash","");hidden.addProperty("capeHidden",true);publish(hidden);
            same(new PlayerSkin(vanilla.texture(),vanilla.textureUrl(),null,vanilla.elytraTexture(),vanilla.model(),vanilla.secure()),"return to vanilla/hidden cape");
            publish(original);same(old,"restore original");
            textures.remove(skinHash);textures.remove("cape:"+capeHash);publish(desired);same(old,"incomplete superseded appearance");
            publish(original);textures.put(skinHash,newSkin);textures.put("cape:"+capeHash,newCape);same(old,"late completion cannot replace latest appearance");
            System.out.println("RIVET_APPEARANCE_SNAPSHOT_OK delayedSkin=true delayedCape=true model=true wings=true vanillaRestore=true staleCompletion=true playerHeadTab=true");
        }finally{textures.put(skinHash,newSkin);textures.put("cape:"+capeHash,newCape);publish(original);}
    }
    private static void publish(JsonObject profile){var message=profile.deepCopy();message.addProperty("kind","appearance");SkinWire.client.accept(message);}
    private static String hash(ResourceLocation id){return id.getPath().substring(id.getPath().lastIndexOf('/')+1);}
    private static void same(PlayerSkin expected,String stage){
        var mc=Minecraft.getInstance();var profile=mc.player.getGameProfile();
        for(var actual:List.of(mc.player.getSkin(),SkinClient.skin(profile.getId()),SkinClient.headSkin(profile),mc.getSkinManager().getInsecureSkin(profile))){
            if(!actual.texture().equals(expected.texture())||!Objects.equals(actual.capeTexture(),expected.capeTexture())||!Objects.equals(actual.elytraTexture(),expected.elytraTexture())||actual.model()!=expected.model())throw new IllegalStateException("Mixed appearance at "+stage+": "+actual+" expected "+expected);
        }
        if(SkullBlockRenderer.getRenderType(SkullBlock.Types.PLAYER,new ResolvableProfile(profile))!=RenderType.entityTranslucent(expected.texture()))throw new IllegalStateException("Skull render consumer diverged at "+stage);
    }
    static byte[] cape()throws Exception{
        var image=new java.awt.image.BufferedImage(64,32,java.awt.image.BufferedImage.TYPE_INT_ARGB);
        for(int y=1;y<17;y++)for(int x=1;x<11;x++)image.setRGB(x,y,0xffbf4678);
        var out=new java.io.ByteArrayOutputStream();javax.imageio.ImageIO.write(image,"PNG",out);return out.toByteArray();
    }
}
