package dev.abros.rivet.core;

import java.util.*;
import com.google.gson.JsonObject;
import static java.nio.charset.StandardCharsets.UTF_8;

public record StudioProject(UUID id, int format, long revision, UUID owner, String name, List<Scene> scenes) {
    public enum Kind { TITLE, FADE, IMAGE, SOUND, EFFECT, COMMAND }
    public enum Curve { LINEAR, SMOOTH, STEP }
    public record Key(int ms, int opacity, int color, Curve curve) {
        public Key {
            check(ms>=0 && opacity>=0 && opacity<=100 && color>=0 && color<=0xffffff);
            Objects.requireNonNull(curve);
        }
        Key blend(Key right,int time) {
            double t=(time-ms)/(double)(right.ms-ms);
            t=switch(curve) {case STEP -> 0; case LINEAR -> t; case SMOOTH -> t*t*(3-2*t);};
            int rgb=0;
            for(int bit=0;bit<=16;bit+=8) {
                int a=(color>>bit)&255,b=(right.color>>bit)&255;
                rgb|=(int)Math.round(a+(b-a)*t)<<bit;
            }
            return new Key(time,(int)Math.round(opacity+(right.opacity-opacity)*t),rgb,curve);
        }
    }
    /** Absolute position within a source clip, shared by both sides of a cut. */
    public record Source(int offset,int length,Integer envelopeStart,Integer envelopeLength){
        public Source(int offset,int length){this(offset,length,null,null);}
        public Source{
            check(offset>=0 && offset<length && length<=StudioSequence.MAX_TIME);
            check(envelopeStart==null?envelopeLength==null:envelopeLength!=null && envelopeStart>=0
                && envelopeStart<=offset && envelopeLength>offset-envelopeStart && envelopeLength<=length-envelopeStart);
        }
    }
    public record Cue(UUID id, Kind kind, int start, int duration, String text, UUID group, Boolean locked, Boolean disabled, List<Key> keys, Integer pad, StudioAsset image, StudioAsset sound, StudioMix mix,StudioEffect effect,StudioCommand command,Source source,StudioMotion motion,List<StudioText.Span> styles) {
        public Cue(UUID id, Kind kind, int start, int duration, String text, UUID group, Boolean locked, Boolean disabled, List<Key> keys, Integer pad, StudioAsset image, StudioAsset sound, StudioMix mix,StudioEffect effect,StudioCommand command,Source source,StudioMotion motion){
            this(id,kind,start,duration,text,group,locked,disabled,keys,pad,image,sound,mix,effect,command,source,motion,null);
        }
        public Cue withText(StudioText value){
            return new Cue(id,kind,start,duration,value.text(),group,locked,disabled,keys,pad,image,sound,mix,effect,command,source,motion,
                value.spans().isEmpty()?null:value.spans());
        }
        public Cue(UUID id,Kind kind,int start,int duration,String text,UUID group,Boolean locked,Boolean disabled,List<Key> keys,Integer pad,StudioAsset image,StudioAsset sound,StudioMix mix,StudioEffect effect,StudioCommand command,Source source){
            this(id,kind,start,duration,text,group,locked,disabled,keys,pad,image,sound,mix,effect,command,source,null);
        }
        public StudioMotion animation(){return motion==null?StudioMotion.initial(sourceLength(),keys!=null || effect!=null):motion;}
        // A split preserves both sides of the original envelope until an edge is edited.
        public int edgeStart(){return source!=null && source.envelopeStart()!=null?source.envelopeStart():sourceOffset();}
        public int edgeLength(){return source!=null && source.envelopeLength()!=null?source.envelopeLength():duration;}
        public StudioMotion transitions(){
            var fade=StudioFade.read(this);
            if(fade==null || motion!=null)return animation().fit(duration);
            var style=StudioMotion.Style.FADE;
            var curve=StudioMotion.Curve.of(StudioMotion.Ease.BOTH);
            return new StudioMotion(new StudioMotion.Edge(style,fade.inMs(),curve),
                new StudioMotion.Edge(style,fade.outMs(),curve),StudioMotion.Pause.FREEZE,List.of());
        }
        public StudioMotion.Pose poseAt(long position){
            long ms=sourceTime(position);
            return animation().pose(ms,ms-edgeStart(),edgeLength());
        }
        public Cue withTransition(boolean exit,StudioMotion.Edge edge){
            var value=transitions();
            int ms=Math.clamp(edge.ms(),0,duration);
            var other=exit?value.in():value.out();
            if(other.ms()>duration-ms)value=value.edge(!exit,new StudioMotion.Edge(other.style(),duration-ms,other.curve()));
            value=value.edge(exit,new StudioMotion.Edge(edge.style(),ms,edge.curve()));
            var fade=StudioFade.read(this);
            if(fade!=null && motion==null){
                var edited=new StudioFade(fade.color(),fade.opacity(),value.in().ms(),value.out().ms());
                return new Cue(id,kind,start,duration,text,group,locked,disabled,edited.keys(duration),pad,null,null,null,null);
            }
            return new Cue(id,kind,start,duration,text,group,locked,disabled,keys,pad,image,sound,mix,effect,command,
                source==null?null:new Source(source.offset(),source.length()),value,styles);
        }
        public Cue animate(StudioMotion value){
            return new Cue(id,kind,start,duration,text,group,locked,disabled,keys,pad,image,sound,mix,effect,command,source,value,styles);
        }
        public long clock(long ms,long padTime,long paused){
            if(pad!=null)return padTime;
            if(paused<=0 || motion==null || ms<start || ms>=start+duration)return ms;
            return switch(motion.pause()){
                case FREEZE -> ms;
                case CONTINUE -> ms+paused;
                case LOOP -> start+(ms-start+paused)%duration;
            };
        }
        public Cue(UUID id, Kind kind, int start, int duration, String text, UUID group, Boolean locked, Boolean disabled, List<Key> keys, Integer pad, StudioAsset image, StudioAsset sound, StudioMix mix,StudioEffect effect,StudioCommand command){
            this(id,kind,start,duration,text,group,locked,disabled,keys,pad,image,sound,mix,effect,command,null);
        }
        public int sourceOffset(){return source==null?0:source.offset;}
        public int sourceLength(){return source==null?duration:source.length;}
        public long sourceTime(long position){return position-start+sourceOffset();}

        public Cue(UUID id, Kind kind, int start, int duration, String text, UUID group, Boolean locked, Boolean disabled, List<Key> keys, Integer pad, StudioAsset image, StudioAsset sound, StudioMix mix, StudioEffect effect) {
            this(id,kind,start,duration,text,group,locked,disabled,keys,pad,image,sound,mix,effect,null);
        }
        public static Cue action(int ms,int duration,StudioCommand command){
            return new Cue(UUID.randomUUID(),Kind.COMMAND,ms,duration,"",null,null,null,null,null,null,null,null,null,command);
        }
        public double property(StudioMotion.Channel axis,long sourceMs){
            if(axis==StudioMotion.Channel.COLOR && (motion==null || motion.keys().stream().noneMatch(k->k.channel()==axis)))
                return sample((int)sourceMs).color;
            return axis.audio()?mixer().value(axis,motion,sourceMs):animation().value(axis,sourceMs);
        }
        public StudioMix mixer(){return mix==null?StudioMix.DEFAULT:mix;}
        public StudioAsset resource(){return effect!=null && effect.binding()!=null?effect.binding().file():asset();}
        public StudioAsset asset(){return image!=null?image:sound;}
        public Cue(UUID id, Kind kind, int start, int duration, String text, UUID group, Boolean locked, Boolean disabled, List<Key> keys,Integer pad,StudioAsset asset){
            this(id,kind,start,duration,text,group,locked,disabled,keys,pad,asset!=null && !asset.audio()?asset:null,asset!=null && asset.audio()?asset:null,null,kind==Kind.EFFECT?StudioEffect.DEFAULT:null);
        }
        public Cue(UUID id, Kind kind, int start, int duration, String text, UUID group, Boolean locked, Boolean disabled, List<Key> keys,Integer pad) {
            this(id,kind,start,duration,text,group,locked,disabled,keys,pad,null);
        }
        public Cue(UUID id, Kind kind, int start, int duration, String text, UUID group, Boolean locked, Boolean disabled, List<Key> keys) {
            this(id,kind,start,duration,text,group,locked,disabled,keys,null);
        }
        public Cue(UUID id, Kind kind, int start, int duration, String text, UUID group, Boolean locked, Boolean disabled) {
            this(id,kind,start,duration,text,group,locked,disabled,null);
        }
        public Cue(UUID id, Kind kind, int start, int duration, String text) {
            this(id,kind,start,duration,text,null,null,null);
        }
        public Cue {
            Objects.requireNonNull(id);
            Objects.requireNonNull(kind);
            if(motion!=null){
                check(command==null);motion.validate(source==null?duration:source.length);
                if(sound==null)for(var k:motion.keys())if(k.channel().audio())
                    check(k.channel()==StudioMotion.Channel.GAIN && effect!=null && effect.binding()!=null &&
                        effect.binding().file()!=null && effect.binding().file().video());
            }
            if(effect!=null && effect.type().screenOnly() && effect.binding()!=null)
                for(var k:effect.binding().keys())check(k.ms()<=(source==null?duration:source.length));
            if(pad!=null)check(pad>=1 && pad<=9);
            if(source!=null)check(command==null && duration<=source.length-source.offset
                && (source.envelopeStart==null || duration<=source.envelopeLength-(source.offset-source.envelopeStart)));
            if(keys!=null) {
                keys=List.copyOf(keys);
                check(!keys.isEmpty());
                int prior=-1;
                for(var key:keys) {
                    check(key.ms>prior && key.ms<=(source==null?duration:source.length));
                    prior=key.ms;
                }
            }
            check(start >= 0 && duration >= 1 && duration <= StudioSequence.MAX_TIME);
            check((kind==Kind.IMAGE)==(image!=null) && (image==null || !image.audio() && !image.program() && !image.model() && !image.video()));
            check((kind==Kind.COMMAND)==(command!=null));
            check(command==null || keys==null && pad==null);
            check((kind==Kind.EFFECT)==(effect!=null));
            check(mix==null || kind==Kind.SOUND);
            check((kind==Kind.SOUND)==(sound!=null) && (sound==null || sound.audio()));
            if(styles!=null){check(kind==Kind.TITLE);styles=new StudioText(text,styles).spans();}
            check(text.length() <= StudioText.LIMIT && (kind == Kind.TITLE ? !text.isBlank() : text.isEmpty()));
        }
        public Key sample(int elapsed) {
            if(keys==null)return new Key(0,100,kind==Kind.TITLE?0xffffff:kind==Kind.EFFECT?(effect.type()==StudioEffect.Type.PULSE?0xffac57:0x996aff):0,Curve.LINEAR);
            if(elapsed<=keys.getFirst().ms)return keys.getFirst();
            int lo=1,hi=keys.size();
            while(lo<hi){
                int mid=(lo+hi)>>>1;
                if(keys.get(mid).ms<=elapsed)lo=mid+1;else hi=mid;
            }
            var prior=keys.get(lo-1);
            return lo==keys.size()?prior:prior.blend(keys.get(lo),elapsed);
        }
        public float opacity(long position) {
            if(Boolean.TRUE.equals(disabled))return 0;
            long elapsed = position - start;
            if(elapsed<0 || elapsed>=duration)return 0;
            elapsed+=sourceOffset();
            if(motion!=null)return motion.alpha(elapsed,elapsed-edgeStart(),edgeLength())*(keys==null?1:sample((int)elapsed).opacity/100f);
            if(keys!=null)return sample((int)elapsed).opacity/100f;
            if(effect!=null)return 1;
            if(kind==Kind.TITLE || kind==Kind.IMAGE){
                int length=edgeLength();
                long t=elapsed-edgeStart();
                var edges=new StudioFade(0,100,sourceLength()/4,sourceLength()/4).fit(length);
                float fraction=Math.min(edges.inMs()==0?1:t/(float)edges.inMs(),
                    edges.outMs()==0?1:(length-t)/(float)edges.outMs());
                return fraction>=1?1:fraction*fraction*(3-2*fraction);
            }
            float t = Math.clamp(Math.min(elapsed, sourceLength() - elapsed) / (sourceLength() * .25f), 0f, 1f);
            return t*t*(3-2*t);
        }
    }
    public record Scene(UUID id, String name, int length, boolean manual, List<Cue> cues, List<Integer> markers, StudioPath camera, StudioPoint actorTarget, Boolean cinematic) {
        public Scene(UUID id,String name,int length,boolean manual,List<Cue> cues,List<Integer> markers,StudioPath camera,StudioPoint actorTarget) {
            this(id,name,length,manual,cues,markers,camera,actorTarget,null);
        }
        public boolean cinema(){return Boolean.TRUE.equals(cinematic);}
        public Scene(UUID id,String name,int length,boolean manual,List<Cue> cues,List<Integer> markers,StudioPath camera) {
            this(id,name,length,manual,cues,markers,camera,null);
        }
        public Scene(UUID id,String name,int length,boolean manual,List<Cue> cues,List<Integer> markers) {
            this(id,name,length,manual,cues,markers,null);
        }
        public Scene(UUID id,String name,int length,boolean manual,List<Cue> cues) {
            this(id,name,length,manual,cues,null);
        }
        public Scene {
            Objects.requireNonNull(id);
            check(!name.isBlank() && name.length() <= 64 && length >= 1 && length <= StudioSequence.MAX_TIME);
            if(camera!=null)check(camera.minimumLength()<=length);
            if(markers!=null) {
                markers=List.copyOf(markers);

                int last=-1;
                for(int time:markers) {check(time>last && time<=length);last=time;}
            }
            cues = List.copyOf(cues);

            for (var cue : cues) check(cue.start <= length - cue.duration);
        }
        // List order breaks ties. The last active cue owns its channel.
        public Frame frame(long ms) {return frame(ms,0,0);}
        public Frame frame(long ms,int pad,long padTime) {
            return frame(ms,pad,padTime,0);
        }
        public Frame frame(long ms,int pad,long padTime,long paused){
            return sample(ms,pad,padTime,paused,null);
        }
        public List<Frame> layers(long ms,int pad,long padTime){
            return layers(ms,pad,padTime,0);
        }
        public List<Frame> layers(long ms,int pad,long padTime,long paused){
            var layers=new ArrayList<Frame>();
            sample(ms,pad,padTime,paused,layers);
            return layers;
        }
        private Frame sample(long ms,int pad,long padTime,long paused,List<Frame> layers){
            float fade = 0, opacity = 0;
            String title = "",caption="";
            List<StudioText.Span> styles=null;
            var effects=new ArrayList<StudioEffect.Sample>();
            StudioAsset image=null;float imageOpacity=0;
            int background=0,ink=0xffffff;
            for (var cue : cues) {
                if(cue.command!=null || cue.pad!=null && cue.pad!=pad)continue;
                long time=cue.clock(ms,padTime,paused);
                if(manual && cinema() && cue.pad==null && cue.sound==null && time>=length)time=length-1;
                float value = cue.opacity(time);
                if (value <= 0) continue;
                if(cue.sound!=null){
                    var mix=cue.mixer();
                    if(!mix.caption().isBlank() && mix.audible(cue.sound,cue.sourceTime(time),cue.motion)){
                        caption=mix.caption();
                        if(layers!=null)layers.add(new Frame(0,"",0,0,0,null,0,caption,List.of()));
                    }
                    continue;
                }
                int rgb=(int)cue.property(StudioMotion.Channel.COLOR,cue.sourceTime(time));
                var pose=cue.motion==null?StudioMotion.Pose.STILL:cue.poseAt(time);
                if(cue.effect!=null){
                    int period=cue.motion!=null && cue.motion.pause()==StudioMotion.Pause.LOOP && cue.pad==null?cue.duration:0;
                    boolean screen=cue.effect.type().screenOnly();
                    effects.add(new StudioEffect.Sample(cue.effect,(int)cue.sourceTime(time),value,rgb,pose,period,
                        screen?cue.edgeStart():0,screen?cue.edgeLength():period,
                        cue.effect.type()==StudioEffect.Type.DISSOLVE || cue.resource()!=null && cue.resource().video()?cue.id():null));
                }
                else if (cue.kind == Kind.FADE) {fade = value; background=rgb;}
                else if(cue.kind==Kind.IMAGE){image=cue.image;imageOpacity=value;}
                else { title = cue.text; styles=cue.styles; opacity = value; ink=rgb; }
                if(layers!=null){
                    layers.add(new Frame(fade,title,opacity,background,ink,image,imageOpacity,"",List.copyOf(effects),pose,styles,cue.motion==null?null:cue.motion.blend()));
                    effects.clear();
                    fade=opacity=imageOpacity=0;
                    title="";styles=null;image=null;
                }
            }
            return new Frame(fade, title, opacity,background,ink,image,imageOpacity,caption,List.copyOf(effects),StudioMotion.Pose.STILL,styles);
        }
    }
    public record Frame(float fade, String title, float opacity, int background, int ink,StudioAsset image,float imageOpacity,String caption,List<StudioEffect.Sample> effects,StudioMotion.Pose pose,List<StudioText.Span> styles,StudioMotion.Blend blend) {
        public Frame(float fade, String title, float opacity, int background, int ink,StudioAsset image,float imageOpacity,String caption,List<StudioEffect.Sample> effects,StudioMotion.Pose pose,List<StudioText.Span> styles){
            this(fade,title,opacity,background,ink,image,imageOpacity,caption,effects,pose,styles,null);
        }
        public Frame(float fade,String title,float opacity,int background,int ink,StudioAsset image,float imageOpacity,String caption,List<StudioEffect.Sample> effects,StudioMotion.Pose pose){
            this(fade,title,opacity,background,ink,image,imageOpacity,caption,effects,pose,null);
        }
        public Frame(float fade,String title,float opacity,int background,int ink,StudioAsset image,float imageOpacity,String caption,List<StudioEffect.Sample> effects){
            this(fade,title,opacity,background,ink,image,imageOpacity,caption,effects,StudioMotion.Pose.STILL);
        }
        public StudioEffect.Sample effect(){return effects.isEmpty()?null:effects.getLast();}
    }
    public StudioProject {
        Objects.requireNonNull(id);
        Objects.requireNonNull(owner);
        check(format == 1 && revision >= 0 && !name.isBlank() && name.length() <= 96);
        scenes = List.copyOf(scenes);
        check(!scenes.isEmpty() && scenes.size() <= 32);
        StudioAsset.manifest(scenes);
        var ids = new HashSet<UUID>();
        for (var scene : scenes) {
            check(ids.add(scene.id));
            if(scene.camera!=null)for(var shot:scene.camera.shots())check(ids.add(shot.id()));
            for (var cue : scene.cues) check(ids.add(cue.id));
        }
    }
    private static void check(boolean ok) {
        if (!ok) throw new IllegalArgumentException("Invalid Studio project");
    }
    public boolean hasCuts(){return scenes.stream().flatMap(scene->scene.cues().stream()).anyMatch(c->c.source()!=null);}
    public boolean hasCommands(){return scenes.stream().flatMap(scene->scene.cues().stream()).anyMatch(c->c.command()!=null);}
    public boolean hasActorTarget(){return scenes.stream().anyMatch(s->s.actorTarget()!=null);}
    public boolean hasEffects(){return scenes.stream().flatMap(scene->scene.cues().stream()).anyMatch(c->c.effect()!=null);}
    public boolean hasMedia(){return scenes.stream().flatMap(scene->scene.cues().stream()).anyMatch(c->c.resource()!=null);}
    public boolean hasSound(){return scenes.stream().flatMap(scene->scene.cues().stream()).anyMatch(c->c.sound()!=null || c.resource()!=null && c.resource().video());}
    public boolean hasCamera() {return scenes.stream().anyMatch(s->s.camera!=null);}
    public StudioProject version(long value) { return new StudioProject(id,format,value,owner,name,scenes); }
    // Parsed decimals use the written value of a float, not its widened double.
    static boolean matches(JsonObject encoded,JsonObject input){
        if(encoded.equals(input))return true;
        try{return Json.parse(encoded.toString(),StudioSequence.DOCUMENT_BYTES).equals(input);}
        catch(java.io.IOException invalid){return false;}
    }
    public JsonObject json() { return Json.GSON.toJsonTree(this).getAsJsonObject(); }
    public static StudioProject decode(JsonObject data) {
        check(data.toString().getBytes(UTF_8).length <= StudioSequence.DOCUMENT_BYTES);
        var project = Json.GSON.fromJson(data,StudioProject.class);
        check(matches(project.json(),data));
        return project;
    }
}
