package dev.abros.rivet.client;

import dev.abros.rivet.core.*;
import java.nio.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import javax.sound.sampled.AudioFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.*;
import net.minecraft.client.sounds.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.*;
import net.minecraft.util.valueproviders.ConstantFloat;

/** One sound instance per active clip. Minecraft owns the channels and local volume. */
final class StudioAudio {
    private static final Map<UUID,Voice> voices=new LinkedHashMap<>();
    private static UUID owner;
    private static long trigger;

    // Keep event audio independent of the vanilla background music slider.
    static SoundSource source(StudioMix mix){
        return mix.speech()?SoundSource.VOICE:SoundSource.RECORDS;
    }
    static void stop(){
        voices.values().forEach(Voice::close);
        voices.clear();owner=null;
    }
    static void tick(){
        var local=StudioWorldEdit.editor();
        if(local!=null){
            var scene=local.worldScene();
            if(local.running() || local.localPause())update(scene.id(),scene,local.position(),0,0,0,local.pausedTime(),local.localPause());
            else stop();
            return;
        }
        var run=ClientStudio.active();
        if(run!=null){
            long position=ClientStudio.position(run);
            update(run.run(),run.scene(),position,run.pad(),ClientStudio.padTime(run),run.trigger(),ClientStudio.paused(run),run.phase()==StudioRun.Phase.PAUSED);
        }else if(Minecraft.getInstance().screen instanceof StudioWorkbench editor && editor.samplePlaying()){
            var scene=editor.sampleScene();
            update(scene.id(),scene,editor.samplePosition(),0,0,0,0,false);
        }else if(run==null && Minecraft.getInstance().screen instanceof StudioWorkbench bench && (bench.running() || bench.localPause())){
            var scene=bench.preview();
            update(scene.id(),scene,bench.position(),0,0,0,bench.pausedTime(),bench.localPause());
        }else if(run==null && Minecraft.getInstance().screen instanceof StudioScreen screen && screen.previewAudio()){
            update(screen.previewScene().id(),screen.previewScene(),screen.previewTime(),0,0,0,0,false);
        }else stop();
    }
    private static void update(UUID id,StudioProject.Scene scene,long position,int pad,long padTime,long stamp,long paused,boolean frozen){
        if(!id.equals(owner)){stop();owner=id;}
        var keep=new HashSet<UUID>();
        float duck=0;
        var music=new ArrayList<Voice>();
        for(var clip:scene.cues().reversed()){
            if(clip.sound()==null || Boolean.TRUE.equals(clip.disabled()) || clip.pad()!=null && clip.pad()!=pad)continue;
            if(frozen && clip.pad()==null && (clip.motion()==null || clip.motion().pause()==StudioMotion.Pause.FREEZE))continue;
            long time=clip.clock(position,padTime,paused);
            if(time<clip.start() || time>=clip.start()+clip.duration())continue;
            var mix=clip.mixer();
            if(!mix.audible(clip.sound(),clip.sourceTime(time)))continue;
            var level=Minecraft.getInstance().level;
            if(level==null || mix.origin()!=null && !level.dimension().location().toString().equals(mix.origin().dimension()))continue;
            var samples=StudioTextures.samples(clip.sound());
            if(samples==null || keep.size()>=32)continue;
            keep.add(clip.id());
            var point=mix.origin()==null?null:StudioSpatial.center(clip,(int)time);
            var voice=voices.get(clip.id());
            if(voice!=null && (!voice.mix.equals(mix) || clip.pad()!=null && stamp!=trigger || Math.abs(time-voice.time)>350)){
                voice.close();voice=null;
            }
            float gain=clip.opacity(time)*mix.gain()/100f;
            if(voice==null){
                voice=new Voice(clip.id(),samples,mix.sampleTime(clip.sourceTime(time)),gain,mix);
                if(point!=null)voice.position(point);
                voices.put(clip.id(),voice);
                Minecraft.getInstance().getSoundManager().play(voice);
            }else if(point!=null)voice.position(point);
            voice.time=time;voice.gain(gain);
            if(!mix.speech())music.add(voice);
            else if(mix.settings().duck()>0){
                float weight=1;
                if(point!=null){
                    var camera=Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
                    weight=(float)Math.max(0,1-camera.distanceTo(point)/mix.settings().radius());
                }
                duck=Math.max(duck,weight*gain*mix.settings().duck()/100f);
            }
        }
        if(duck>0)for(var voice:music)voice.attenuate(1-duck);
        trigger=stamp;
        voices.entrySet().removeIf(entry->{
            if(keep.contains(entry.getKey()))return false;
            entry.getValue().close();return true;
        });
    }
    static int playing(){return voices.size();}
    private static final class Voice extends AbstractTickableSoundInstance {
        private final StudioPcm pcm;
        private final StudioMix mix;
        private final long offset;
        private final boolean repeat;
        private long time;
        Voice(UUID id,StudioPcm pcm,long offset,float volume,StudioMix mix){
            super(SoundEvent.createVariableRangeEvent(ResourceLocation.fromNamespaceAndPath("rivet","studio/"+id)),
                source(mix),SoundInstance.createUnseededRandom());
            this.mix=mix;this.pitch=mix.settings().speed()/100f;
            this.pcm=pcm;this.offset=offset;this.volume=volume;
            repeat=mix.repeat();
            var point=mix.origin();
            if(point==null){relative=true;attenuation=SoundInstance.Attenuation.NONE;}
            else {x=point.x();y=point.y();z=point.z();}
        }
        void position(net.minecraft.world.phys.Vec3 point){x=point.x;y=point.y;z=point.z;}
        void attenuate(float factor){volume*=factor;}
        void gain(float value){volume=value;}
        void close(){stop();Minecraft.getInstance().getSoundManager().stop(this);}
        @Override public void tick(){}
        @Override public boolean canStartSilent(){return true;}
        @Override public WeighedSoundEvents resolve(SoundManager manager){
            sound=new Sound(location,ConstantFloat.of(1),ConstantFloat.of(1),1,Sound.Type.FILE,true,false,mix.settings().radius());
            return new WeighedSoundEvents(location,null);
        }
        @Override public CompletableFuture<AudioStream> getStream(SoundBufferLibrary library,Sound sound,boolean loop){
            return CompletableFuture.completedFuture(new AudioStream(){
                private final AudioFormat format=new AudioFormat(pcm.rate(),16,1,true,false);
                private int cursor=pcm.position(offset);
                public AudioFormat getFormat(){return format;}
                public ByteBuffer read(int size){
                    if(cursor<0)return null;
                    int n=repeat?size:Math.min(size,pcm.size()-cursor);
                    var data=ByteBuffer.allocateDirect(n).order(ByteOrder.LITTLE_ENDIAN);
                    cursor=pcm.read(data,cursor);
                    if(!repeat && cursor==0)cursor=-1;
                    return data.flip();
                }
                public void close(){}
            });
        }
    }
    private StudioAudio(){}
}
