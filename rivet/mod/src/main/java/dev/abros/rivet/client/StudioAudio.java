package dev.abros.rivet.client;

import dev.abros.rivet.core.*;
import dev.abros.rivet.core.StudioMotion.Channel;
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
            boolean video=clip.resource()!=null && clip.resource().video();
            if(video && (ClientStudio.active()!=null?ClientStudio.muteMovies:
                Minecraft.getInstance().screen instanceof StudioWorkbench bench && bench.muteMovies()))continue;
            if(!video && clip.sound()==null || Boolean.TRUE.equals(clip.disabled()) || clip.pad()!=null && clip.pad()!=pad)continue;
            if(frozen && clip.pad()==null && (clip.motion()==null || clip.motion().pause()==StudioMotion.Pause.FREEZE))continue;
            long time=clip.clock(position,padTime,paused);
            if(time<clip.start() || time>=clip.start()+clip.duration())continue;
            var mix=video?new StudioMix(100,false,false,"",null):clip.mixer();
            if(!video && !mix.audible(clip.sound(),clip.sourceTime(time),clip.motion()))continue;
            var level=Minecraft.getInstance().level;
            if(level==null || mix.origin()!=null && !level.dimension().location().toString().equals(mix.origin().dimension()))continue;
            var movie=video?StudioSkyShader.audio(clip.resource()):null;
            var samples=video?null:StudioTextures.samples(clip.sound());
            if(video && (movie==null || clip.sourceTime(time)>=movie.duration))continue;
            if(!video && samples==null || keep.size()>=32)continue;
            keep.add(clip.id());
            var point=mix.origin()==null?null:StudioSpatial.center(clip,(int)time);
            var voice=voices.get(clip.id());
            if(voice!=null && (voice.pcm!=samples || voice.movie!=movie || video && Math.abs(clip.sourceTime(time)-voice.offset-(ClientStudio.now()-voice.started))>180 || Math.abs(clip.sourceTime(time)-voice.lastSource)>350 || !voice.mix.equals(mix) || clip.pad()!=null && stamp!=trigger || Math.abs(time-voice.time)>350)){
                voice.close();voice=null;
            }
            long source=clip.sourceTime(time);
            float gain=clip.opacity(time)*(float)clip.property(Channel.GAIN,source)/100f;
            float radius=(float)clip.property(Channel.RADIUS,source);
            boolean variableRadius=point!=null && clip.motion()!=null && clip.motion().keys().stream().anyMatch(k->k.channel()==Channel.RADIUS);
            float weight=point==null?1:(float)Math.max(0,1-Minecraft.getInstance().gameRenderer.getMainCamera().getPosition().distanceTo(point)/radius);
            if(variableRadius)gain*=weight;
            if(voice==null){
                voice=new Voice(clip.id(),movie,samples,mix.sampleTime(source,clip.motion()),gain,mix);
                if(variableRadius)voice.dynamicRadius();
                if(point!=null)voice.position(point);
                voices.put(clip.id(),voice);
                Minecraft.getInstance().getSoundManager().play(voice);
            }else if(point!=null)voice.position(point);
            voice.speed((float)clip.property(Channel.SPEED,source));
            voice.lastSource=source;voice.time=time;voice.gain(gain);
            if(!mix.speech())music.add(voice);
            else duck=Math.max(duck,(variableRadius?1:weight)*gain*(float)clip.property(Channel.DUCK,source)/100f);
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
        private final StudioMovie movie;
        private volatile boolean closed;
        private volatile Process decoder;
        private final StudioMix mix;
        private final long offset;
        private final long started=ClientStudio.now();
        private final boolean repeat;
        private long time,lastSource;
        Voice(UUID id,StudioMovie movie,StudioPcm pcm,long offset,float volume,StudioMix mix){
            super(SoundEvent.createVariableRangeEvent(ResourceLocation.fromNamespaceAndPath("rivet","studio/"+id)),
                source(mix),SoundInstance.createUnseededRandom());
            this.mix=mix;this.pitch=mix.settings().speed()/100f;
            this.movie=movie;this.pcm=pcm;this.offset=offset;this.volume=volume;
            repeat=mix.repeat();
            var point=mix.origin();
            if(point==null){relative=true;attenuation=SoundInstance.Attenuation.NONE;}
            else {x=point.x();y=point.y();z=point.z();}
        }
        void position(net.minecraft.world.phys.Vec3 point){x=point.x;y=point.y;z=point.z;}
        void attenuate(float factor){volume*=factor;}
        void speed(float percent){pitch=percent/100f;}
        void dynamicRadius(){attenuation=SoundInstance.Attenuation.NONE;}
        void gain(float value){volume=value;}
        void close(){closed=true;var p=decoder;if(p!=null)p.destroyForcibly();stop();Minecraft.getInstance().getSoundManager().stop(this);}
        @Override public void tick(){}
        @Override public boolean canStartSilent(){return true;}
        @Override public WeighedSoundEvents resolve(SoundManager manager){
            sound=new Sound(location,ConstantFloat.of(1),ConstantFloat.of(1),1,Sound.Type.FILE,true,false,mix.settings().radius());
            return new WeighedSoundEvents(location,null);
        }
        @Override public CompletableFuture<AudioStream> getStream(SoundBufferLibrary library,Sound sound,boolean loop){
            if(movie!=null){
                var result=new CompletableFuture<AudioStream>();
                Thread.ofVirtual().name("Rivet movie audio").start(()->{
                    try{
                        var process=movie.sound(offset+Math.max(0,ClientStudio.now()-started));
                        decoder=process;
                        if(closed){process.destroyForcibly();result.cancel(false);return;}
                        var input=process.getInputStream();
                        var queue=new java.util.concurrent.ArrayBlockingQueue<byte[]>(24);
                        var end=new byte[0];
                        var stream=new AudioStream(){
                            public AudioFormat getFormat(){return new AudioFormat(48000,16,2,true,false);}
                            byte[] chunk;
                            int at;
                            public ByteBuffer read(int size){
                                var out=ByteBuffer.allocateDirect(size);
                                while(out.hasRemaining()){
                                    if(chunk==end)break;
                                    if(chunk==null || at==chunk.length){chunk=queue.poll();at=0;}
                                    if(chunk==null){out.position(size);break;}
                                    int n=Math.min(out.remaining(),chunk.length-at);
                                    out.put(chunk,at,n);at+=n;
                                }
                                return out.position()==0?null:out.flip();
                            }
                            public void close(){closed=true;process.destroyForcibly();}
                        };
                        try(input){
                            while(!closed){
                                byte[] part=input.readNBytes(48000);
                                while(!closed && !queue.offer(part.length==0?end:part,100,java.util.concurrent.TimeUnit.MILLISECONDS)){}
                                if(queue.size()>=16 || part.length==0)result.complete(stream);
                                if(part.length==0)break;
                            }
                        }finally{process.destroyForcibly();if(closed)result.cancel(false);}
                    }catch(Exception e){result.completeExceptionally(e);}
                });
                return result;
            }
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
