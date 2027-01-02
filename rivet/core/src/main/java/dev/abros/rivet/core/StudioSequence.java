package dev.abros.rivet.core;

import com.google.gson.JsonObject;
import java.util.*;
import java.util.zip.*;
import static dev.abros.rivet.core.StudioProject.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Authoring format 2. A single time axis, independent of the playback wire format. */
public record StudioSequence(int format,UUID id,UUID owner,long revision,String name,int length,
                             boolean anchored,List<Anchor> anchors,List<Track> tracks,StudioPath camera,Organization organization) {
    public StudioSequence(int format,UUID id,UUID owner,long revision,String name,int length,boolean anchored,
                          List<Anchor> anchors,List<Track> tracks,StudioPath camera){
        this(format,id,owner,revision,name,length,anchored,anchors,tracks,camera,null);
    }
    /** Virtual folders contain references only. No project value is ever used as a filesystem path. */
    public record Organization(Map<String,Set<UUID>> groups,Map<String,List<String>> folders){
        public Organization{

            var members=new TreeMap<String,Set<UUID>>();
            groups.forEach((name,ids)->{
                check(label(name));
                members.put(name,Collections.unmodifiableSet(new TreeSet<>(ids)));
            });
            var bins=new TreeMap<String,List<String>>();
            for(var entry:folders.entrySet()){
                String path=entry.getKey();
                var parts=path.split("/",-1);
                check(Arrays.stream(parts).allMatch(StudioSequence::label));
                check(parts.length==1 || folders.containsKey(path.substring(0,path.lastIndexOf('/'))));
                var refs=entry.getValue();
                check(new HashSet<>(refs).size()==refs.size() && refs.stream().allMatch(id->id.length()<=100));
                bins.put(path,List.copyOf(refs));
            }
            groups=Collections.unmodifiableMap(members);
            folders=Collections.unmodifiableMap(bins);
        }
    }
    private static final Organization EMPTY=new Organization(Map.of(),Map.of());
    public Organization library(){return organization==null?EMPTY:organization;}
    public StudioSequence organize(Organization value){
        return new StudioSequence(format,id,owner,revision,name,length,anchored,anchors,tracks,camera,value);
    }
    public enum Stop { DEFAULT, WAIT, PASS }
    public enum Condition { DIRECTOR, TIMER, ANY, ALL, SCORE, SIGNAL }
    public record Gate(Condition condition,int value,String source,StudioPoint point,Integer target){
        public Gate{
            check(condition!=null && (target==null || target>0));
            check((condition==Condition.ANY || condition==Condition.ALL)==(point!=null));
            check((condition==Condition.SCORE || condition==Condition.SIGNAL)==(source!=null));
            if(source!=null)check(source.matches("[a-zA-Z0-9_.-]{1,32}"));
            if(point!=null)check(value>=1 && value<=512);
            if(condition==Condition.TIMER)check(value>=100 && value<=StudioSequence.MAX_TIME);
        }
        public Gate target(Integer next){return new Gate(condition,value,source,point,next);}
    }
    public enum Part { CLIP, START, END, KEY }
    public record Link(UUID id,Part part,int sourceMs){
        public Link{check(id!=null && part!=null && sourceMs>=0 && (part==Part.KEY || sourceMs==0));}
    }
    public record Anchor(int ms,String name,Stop stop,Gate gate,List<Link> links) {
        public Anchor(int ms,String name,Stop stop,Gate gate){this(ms,name,stop,gate,null);}
        public List<Link> attached(){return links==null?List.of():links;}
        public Anchor linked(List<Link> value){return new Anchor(ms,name,stop,gate,value.isEmpty()?null:value);}
        public Anchor(int ms,String name,Stop stop){this(ms,name,stop,null);}
        public Anchor { if(links!=null)links=List.copyOf(links);check(ms>0 && label(name) && stop!=null); }
    }
    public record Clip(Cue cue,String audience) {
        public Clip { check(cue!=null && (cue.command()==null || audience==null)); }
        /** A numeric start change moves the clip. Only a left grip consumes source time. */
        public Clip resize(int start,int duration,boolean leftGrip){
            if(duration==cue.duration() || cue.command()!=null)return at(start,duration,false);
            var fade=StudioFade.read(cue);
            if(fade!=null && cue.motion()==null){
                var keys=cue.keys()==null?null:fade.fit(duration).keys(duration);
                return new Clip(new Cue(cue.id(),cue.kind(),start,duration,cue.text(),cue.group(),cue.locked(),
                    cue.disabled(),keys,cue.pad(),null,null,null,null),audience);
            }
            int offset=leftGrip?Math.max(0,cue.sourceOffset()+start-cue.start()):cue.sourceOffset();
            int length=Math.max(cue.sourceLength(),Math.addExact(offset,duration));
            var source=offset==0 && duration==length?null:new Source(offset,length);
            return new Clip(new Cue(cue.id(),cue.kind(),start,duration,cue.text(),cue.group(),cue.locked(),
                cue.disabled(),cue.keys(),cue.pad(),cue.image(),cue.sound(),cue.mix(),cue.effect(),null,source,
                cue.motion(),cue.styles()),audience);
        }
        public Clip at(int start,int duration,boolean copy){
            return new Clip(new Cue(copy?UUID.randomUUID():cue.id(),cue.kind(),start,duration,cue.text(),cue.group(),
                cue.locked(),cue.disabled(),cue.keys(),cue.pad(),cue.image(),cue.sound(),cue.mix(),cue.effect(),cue.command(),cue.source(),cue.motion(),cue.styles()),audience);
        }
    }
    public record Track(String name,boolean locked,boolean muted,List<Clip> clips,Integer color,String folder) {
        public Track(String name,boolean locked,boolean muted,List<Clip> clips){this(name,locked,muted,clips,null,null);}
        public Track items(List<Clip> value){return new Track(name,locked,muted,value,color,folder);}
        public Track {
            check(label(name) && (folder==null || label(folder)));
            clips=clips.stream().sorted(Comparator.comparingInt(c->c.cue.start())).toList();
            int edge=0;
            for(var clip:clips){
                check(clip.cue.start()>=edge);
                edge=Math.addExact(clip.cue.start(),clip.cue.duration());
            }
        }
        public List<Clip> visible(int start,int end){
            int lo=0,hi=clips.size();
            while(lo<hi){
                int mid=(lo+hi)>>>1;
                var cue=clips.get(mid).cue;
                if(cue.start()+cue.duration()<start)lo=mid+1;else hi=mid;
            }
            int first=lo;
            hi=clips.size();
            while(lo<hi){
                int mid=(lo+hi)>>>1;
                if(clips.get(mid).cue.start()<=end)lo=mid+1;else hi=mid;
            }
            return clips.subList(first,lo);
        }
        public boolean fits(int start,int end){
            return !locked && clips.stream().noneMatch(c->start<c.cue.start()+c.cue.duration() && end>c.cue.start());
        }
    }
    private static boolean label(String s){return s!=null && !s.isBlank() && s.length()<=48;}
    private static void check(boolean ok){if(!ok)throw new IllegalArgumentException("Invalid Studio sequence");}
    public StudioSequence {
        check(format==2 && owner!=null && id!=null && revision>=0 && label(name) && length>=1 && length<=StudioSequence.MAX_TIME);
        anchors=List.copyOf(anchors);
        tracks=List.copyOf(tracks);
        check(!tracks.isEmpty());
        int last=0;
        for(var a:anchors){check(a.ms>last && a.ms<length);last=a.ms;}
        for(var a:anchors)if(a.gate!=null && a.gate.target!=null){
            check(a.gate.target!=a.ms && anchors.stream().anyMatch(t->t.ms==a.gate.target));
        }
        var ids=new HashSet<UUID>();
        for(var t:tracks)for(var c:t.clips){
            check(c.audience==null || organization!=null && organization.groups.containsKey(c.audience));
            check(ids.add(c.cue.id()) && c.cue.start()<=length-c.cue.duration());
        }

        var linked=new HashSet<UUID>();
        for(var a:anchors)for(var link:a.attached())check(ids.contains(link.id) && linked.add(link.id));
        if(camera!=null)check(camera.minimumLength()<=length);
    }
    /** Return the same document for an invalid drop. Adjacent anchors never overwrite one another. */
    public StudioSequence relocateAnchor(int index,int ms){
        var old=anchors.get(index);
        if(ms<=0 || ms>=length || anchors.stream().anyMatch(a->a.ms==ms))return this;
        var list=new ArrayList<>(anchors);
        var next=new ArrayList<Link>();
        var lanes=new ArrayList<>(tracks);
        try{
            int delta=ms-old.ms;
            var links=new HashMap<UUID,Link>();
            for(var link:old.attached())links.put(link.id,link);
            for(int i=0;i<lanes.size() && !links.isEmpty();i++){
                var track=tracks.get(i);
                var items=new ArrayList<Clip>();
                for(var clip:track.clips){
                    var q=clip.cue;var link=links.remove(q.id());
                    if(link==null){items.add(clip);continue;}
                    check(!track.locked && !Boolean.TRUE.equals(q.locked()));
                    items.add(switch(link.part){
                        case CLIP -> clip.at(q.start()+delta,q.duration(),false);
                        case START -> clip.resize(q.start()+delta,q.duration()-delta,true);
                        case END -> clip.resize(q.start(),q.duration()+delta,false);
                        case KEY -> new Clip(moveKeys(q,link.sourceMs,link.sourceMs+delta),clip.audience);
                    });
                    next.add(link.part==Part.KEY?new Link(link.id,link.part,link.sourceMs+delta):link);
                }
                lanes.set(i,track.items(items));
            }
        }catch(IllegalArgumentException ex){return this;}
        list.set(index,new Anchor(ms,old.name,old.stop,old.gate).linked(next));
        list.replaceAll(a->a.gate!=null && Objects.equals(a.gate.target,old.ms)
            ?new Anchor(a.ms,a.name,a.stop,a.gate.target(ms),a.links):a);
        list.sort(Comparator.comparingInt(Anchor::ms));
        try{return edit(lanes,list);}catch(IllegalArgumentException ex){return this;}
    }
    private static Cue moveKeys(Cue q,int from,int to){
        check(to>=q.sourceOffset() && to<=q.sourceOffset()+q.duration());
        var m=q.animation();
        boolean motion=m.keys().stream().anyMatch(k->k.ms()==from);
        if(motion)q=q.animate(new StudioMotion(m.in(),m.out(),m.pause(),m.keys().stream()
            .map(k->k.ms()==from?new StudioMotion.Key(k.channel(),to,k.value(),k.curve()):k)
            .sorted(Comparator.comparingInt(StudioMotion.Key::ms)).toList(),m.blend()));
        var binding=q.effect()==null?null:q.effect().binding();
        if(binding==null || binding.keys().stream().noneMatch(k->k.ms()==from)){check(motion);return q;}
        var updated=new StudioBinding(binding.file(),binding.values(),binding.keys().stream()
            .map(k->k.ms()==from?new StudioBinding.Key(k.id(),to,k.value(),k.curve()):k).toList());
        return new Cue(q.id(),q.kind(),q.start(),q.duration(),q.text(),q.group(),q.locked(),q.disabled(),q.keys(),q.pad(),
            q.image(),q.sound(),q.mix(),q.effect().bind(updated),q.command(),q.source(),q.motion(),q.styles());
    }
    public StudioSequence link(Set<UUID> ids,int index,Part part,int sourceMs){
        var marks=new ArrayList<Anchor>();
        for(var a:anchors){
            var links=new ArrayList<>(a.attached());
            links.removeIf(l->ids.contains(l.id));
            if(marks.size()==index)for(var id:ids)links.add(new Link(id,part,sourceMs));
            marks.add(a.linked(links));
        }
        return edit(tracks,marks);
    }
    private int firstAfter(long time){
        int lo=0,hi=anchors.size();
        while(lo<hi){
            int mid=(lo+hi)>>>1;
            if(anchors.get(mid).ms<=time)lo=mid+1;else hi=mid;
        }
        return lo;
    }
    public int previous(long time){
        int i=time<=0?0:firstAfter(time-1);
        return i==0?0:anchors.get(i-1).ms;
    }
    public int next(long time,boolean stopsOnly){
        for(int i=firstAfter(time);i<anchors.size();i++){
            var a=anchors.get(i);
            if(!stopsOnly || a.gate!=null || a.stop==Stop.WAIT || anchored && a.stop==Stop.DEFAULT)return a.ms;
        }
        return length;
    }
    public Map<UUID,Set<UUID>> restrictedClips(){
        var result=new HashMap<UUID,Set<UUID>>();
        for(var t:tracks)for(var c:t.clips)if(c.audience!=null)
            result.put(c.cue.id(),library().groups.get(c.audience));
        return result;
    }
    public boolean visible(UUID clip,UUID viewer){
        for(var track:tracks)for(var c:track.clips)if(c.cue.id().equals(clip))return c.audience==null || library().groups.get(c.audience).contains(viewer);
        return false;
    }
    public StudioSequence edit(List<Track> lanes,List<Anchor> marks){
        if(marks.stream().anyMatch(a->a.links!=null)){
            var ids=new HashSet<UUID>();
            for(var t:lanes)for(var c:t.clips)ids.add(c.cue.id());
            marks=marks.stream().map(a->a.linked(a.attached().stream().filter(l->ids.contains(l.id)).toList())).toList();
        }
        return new StudioSequence(format,id,owner,revision,name,length,anchored,marks,lanes,camera,organization);
    }
    public StudioSequence split(int track,UUID clip,int ms){
        var lane=tracks.get(track);
        check(!lane.locked);
        var original=lane.clips.stream().filter(c->c.cue.id().equals(clip)).findFirst().orElseThrow();
        var q=original.cue;
        int left=ms-q.start(),right=q.duration()-left;
        check(left>=1 && right>=1 && q.command()==null && !Boolean.TRUE.equals(q.locked()));
        var list=new ArrayList<>(lane.clips);
        list.remove(original);
        list.add(slice(original,q.id(),q.start(),left));
        list.add(slice(original,UUID.randomUUID(),ms,right));
        var lanes=new ArrayList<>(tracks);
        lanes.set(track,lane.items(list));
        return edit(lanes,anchors);
    }
    private static Clip slice(Clip clip,UUID id,int start,int duration){
        var q=clip.cue;
        var source=new Source(Math.toIntExact(q.sourceTime(start)),q.sourceLength(),q.edgeStart(),q.edgeLength());
        return new Clip(new Cue(id,q.kind(),start,duration,q.text(),q.group(),q.locked(),q.disabled(),q.keys(),
            q.pad(),q.image(),q.sound(),q.mix(),q.effect(),null,source,q.motion(),q.styles()),clip.audience);
    }
    public record Snap(int delta,int guide){}
    public Snap snap(Cue cue,StudioTimeline.Grip grip,int delta,int cursor,int tolerance){
        var points=new StudioSnap(this,Set.of(cue.id()),cursor,-1,0);
        int start=cue.start(),end=start+cue.duration();
        var result=switch(grip){
            case BODY -> points.resolve(delta,tolerance,start,end);
            case START -> points.resolve(delta,tolerance,start);
            case END -> points.resolve(delta,tolerance,end);
        };
        if(grip==StudioTimeline.Grip.START && result.delta()>=cue.duration() ||
            grip==StudioTimeline.Grip.END && result.delta()<=-cue.duration())return new Snap(delta,-1);
        return result;
    }
    public StudioSequence move(UUID clip,int destination,int start,int duration,boolean copy){
        var lanes=new ArrayList<>(tracks);
        for(int i=0;i<tracks.size();i++){
            var source=tracks.get(i);
            for(var c:source.clips)if(c.cue.id().equals(clip)){
                check(!source.locked && !Boolean.TRUE.equals(c.cue.locked()));
                if(!copy)lanes.set(i,source.items(source.clips.stream().filter(k->k!=c).toList()));
                var target=lanes.get(destination);
                check(!target.locked);
                var items=new ArrayList<>(target.clips);
                items.add(copy?c.at(start,duration,true):c.resize(start,duration,start!=c.cue.start()));
                lanes.set(destination,target.items(items));
                return edit(lanes,anchors);
            }
        }
        throw new IllegalArgumentException();
    }
    public StudioSequence batch(Set<UUID> ids,int delta,int rowShift,boolean copy,boolean remove){
        check(!ids.isEmpty());
        var result=new ArrayList<Track>();
        var source=new ArrayList<Clip>();
        var rows=new ArrayList<Integer>();
        for(int i=0;i<tracks.size();i++){
            var t=tracks.get(i);
            var kept=new ArrayList<Clip>();
            for(var clip:t.clips){
                if(ids.contains(clip.cue.id())){
                    check(!t.locked && !Boolean.TRUE.equals(clip.cue.locked()));
                    source.add(clip);rows.add(i+rowShift);
                    if(!copy || remove)continue;
                }
                kept.add(clip);
            }
            result.add(t.items(kept));
        }
        check(source.size()==ids.size());
        if(!remove)for(int n=0;n<source.size();n++){
            int i=rows.get(n);
            check(i>=0 && i<result.size());
            var target=result.get(i);
            check(!target.locked);
            var list=new ArrayList<>(target.clips);
            var c=source.get(n);
            list.add(c.at(c.cue.start()+delta,c.cue.duration(),copy));
            result.set(i,target.items(list));
        }
        return edit(result,anchors);
    }
    public enum EditMode { NORMAL, INSERT, OVERWRITE }
    /** Insert or replace in a single lane, retaining source offsets of surviving fragments. */
    public StudioSequence place(int destination,Clip value,EditMode mode,boolean copy){
        var q=value.cue;
        int start=q.start(),end=start+q.duration(),size=Math.max(length,end);
        var lanes=new ArrayList<Track>();
        for(int i=0;i<tracks.size();i++){
            var t=tracks.get(i);
            var items=new ArrayList<Clip>();
            if(i==destination)check(!t.locked);
            for(var c:t.clips){
                var old=c.cue;
                if(!copy && old.id().equals(q.id())){check(!t.locked && !Boolean.TRUE.equals(old.locked()));continue;}
                int left=old.start(),right=left+old.duration();
                if(i!=destination || mode==EditMode.NORMAL || right<=start || mode==EditMode.OVERWRITE && left>=end){
                    items.add(c);continue;
                }
                check(!Boolean.TRUE.equals(old.locked()));
                if(mode==EditMode.INSERT && left>=start){
                    items.add(c.at(left+q.duration(),old.duration(),false));size=Math.max(size,right+q.duration());continue;
                }
                check(old.command()==null);
                if(left<start)items.add(slice(c,old.id(),left,start-left));
                int cut=mode==EditMode.INSERT?start:end;
                if(right>cut){
                    var tail=slice(c,left<start?UUID.randomUUID():old.id(),cut,right-cut);
                    items.add(tail.at(end,right-cut,false));size=Math.max(size,end+right-cut);
                }
            }
            if(i==destination)items.add(value.at(start,q.duration(),copy));
            lanes.add(t.items(items));
        }
        check(destination>=0 && destination<tracks.size());
        return new StudioSequence(format,id,owner,revision,name,size,anchored,anchors,tracks,camera,organization).edit(lanes,anchors);
    }
    public StudioSequence group(Set<UUID> ids,UUID group){
        var lanes=new ArrayList<Track>();
        for(var t:tracks){
            var clips=new ArrayList<Clip>();
            for(var c:t.clips){
                var q=c.cue;
                if(!ids.contains(q.id())){clips.add(c);continue;}
                check(!t.locked && !Boolean.TRUE.equals(q.locked()));
                clips.add(new Clip(new Cue(q.id(),q.kind(),q.start(),q.duration(),q.text(),group,q.locked(),q.disabled(),q.keys(),
                    q.pad(),q.image(),q.sound(),q.mix(),q.effect(),q.command(),q.source(),q.motion(),q.styles()),c.audience));
            }
            lanes.add(t.items(clips));
        }
        return edit(lanes,anchors);
    }
    public StudioSequence transition(Set<UUID> ids){
        check(ids.size()==2);
        var pair=tracks.stream().flatMap(t->t.clips.stream()).map(Clip::cue).filter(q->ids.contains(q.id()))
            .sorted(Comparator.comparingInt(Cue::start)).toList();
        check(pair.size()==2);
        var a=pair.getFirst();var b=pair.getLast();
        int overlap=a.start()+a.duration()-b.start();
        check(overlap>0 && overlap<a.duration() && overlap<b.duration());
        var lanes=new ArrayList<Track>();
        var edge=new StudioMotion.Edge(StudioMotion.Style.FADE,overlap,StudioMotion.Curve.of(StudioMotion.Ease.LINEAR));
        for(var t:tracks){
            var clips=new ArrayList<Clip>();
            for(var c:t.clips){
                var q=c.cue;
                if(ids.contains(q.id())){
                    check(!t.locked && !Boolean.TRUE.equals(q.locked()) && q.command()==null);
                    clips.add(new Clip(q.withTransition(q==a,edge),c.audience));
                }else clips.add(c);
            }
            lanes.add(t.items(clips));
        }
        return edit(lanes,anchors);
    }
    public StudioSequence duplicateTrack(int index,String name){
        var lanes=new ArrayList<>(tracks);
        var t=tracks.get(index);
        var clips=t.clips.stream().map(c->c.at(c.cue.start(),c.cue.duration(),true)).toList();
        lanes.add(index+1,new Track(name,false,t.muted,clips,t.color,t.folder));
        return edit(lanes,anchors);
    }
    public StudioSequence moveTrack(int from,int to){
        var next=new ArrayList<>(tracks);
        check(!next.get(from).locked);
        next.add(to,next.remove(from));
        return edit(next,anchors);
    }
    public StudioSequence removeTrack(int index){
        var next=new ArrayList<>(tracks);
        var track=next.remove(index);
        check(!track.locked);
        if(next.isEmpty())next.add(new Track(track.name,false,false,List.of()));
        return edit(next,anchors);
    }
    // Painter's order. The first row in the editor covers lower rows.
    public StudioProject playback(){
        var cues=tracks.reversed().stream().filter(t->!t.muted).flatMap(t->t.clips.stream()).map(Clip::cue).toList();
        var starts=new HashMap<Integer,Integer>();
        for(var cue:cues)if(cue.pad()!=null)starts.merge(cue.pad(),cue.start(),Math::min);
        if(!starts.isEmpty())cues=cues.stream().map(q->q.pad()==null?q:
            new Clip(q,null).at(q.start()-starts.get(q.pad()),q.duration(),false).cue()).toList();
        var frame=new Scene(id,name,length,false,cues,anchors.stream().map(Anchor::ms).toList(),camera);
        return new StudioProject(id,1,revision,owner,name,List.of(frame));
    }
    public StudioSequence withCamera(StudioPath path){
        return new StudioSequence(format,id,owner,revision,name,length,anchored,anchors,tracks,path,organization);
    }
    public StudioSequence version(long value){return new StudioSequence(format,id,owner,value,name,length,anchored,anchors,tracks,camera,organization);}
    public JsonObject json(){return Json.GSON.toJsonTree(this).getAsJsonObject();}
    // Keep the format discriminator readable by StudioStore and old rows unchanged.
    // Leave headroom for additions during drag, trim and playback.
    public static final int MAX_TIME=Integer.MAX_VALUE/4;
    public static final int DOCUMENT_BYTES=2*1024*1024;
    private static final int ROW_BYTES=7400;
    public JsonObject storage(){
        var data=json();
        byte[] raw=data.toString().getBytes(UTF_8);
        if(raw.length<=ROW_BYTES)return data;
        check(raw.length<=DOCUMENT_BYTES);
        var compressor=new Deflater(Deflater.BEST_SPEED);
        try{
            compressor.setInput(raw);
            compressor.finish();
            byte[] buffer=new byte[raw.length];
            int count=compressor.deflate(buffer);
            if(!compressor.finished())return data;
            var packed=new JsonObject();
            packed.addProperty("format",format);
            packed.addProperty("zlib",Base64.getEncoder().encodeToString(Arrays.copyOf(buffer,count)));
            if(packed.toString().length()>=raw.length)return data;
            return packed;
        }finally{compressor.end();}
    }
    private static JsonObject unpack(JsonObject data){
        check(data.size()==2 && data.has("format") && "2".equals(data.get("format").toString())
            && data.toString().getBytes(UTF_8).length<=DOCUMENT_BYTES && data.get("zlib").isJsonPrimitive());
        var inflater=new Inflater();
        try{
            inflater.setInput(Base64.getDecoder().decode(data.get("zlib").getAsString()));
            byte[] raw=new byte[DOCUMENT_BYTES+1];
            int count=inflater.inflate(raw);
            check(count<=DOCUMENT_BYTES && inflater.finished() && inflater.getRemaining()==0);
            String text=UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(raw,0,count)).toString();
            return Json.parse(text,DOCUMENT_BYTES);
        }catch(java.io.IOException|DataFormatException ex){
            throw new IllegalArgumentException("Invalid compressed sequence",ex);
        }finally{inflater.end();}
    }
    public static StudioSequence decode(JsonObject data){
        if(data.has("zlib"))data=unpack(data);
        check(data.toString().getBytes(UTF_8).length<=DOCUMENT_BYTES);
        var result=Json.GSON.fromJson(data,StudioSequence.class);
        check(StudioProject.matches(result.json(),data));
        result.playback();
        return result;
    }
}
