package dev.abros.rivet.core;

import java.util.UUID;

/** Owned by one server tick thread. All timestamps use the same monotonic clock. */
public final class StudioRun {
    public enum Phase { PLAYING, PAUSED, WAITING, HOLD, FINISHED, RESET }
    public record Snapshot(UUID run, long revision, int pass, long sequence, Phase phase,
                           StudioProject.Scene scene, long position,int pad,long padTime,long trigger,long paused) {}
    private final UUID run = UUID.randomUUID();
    private StudioProject project;
    private StudioSequence timeline;
    public StudioSequence timeline(){return timeline;}
    public boolean matches(String token){return run.toString().equals(token);}
    public StudioRun(StudioSequence timeline,int position,long now){
        this(timeline.playback(),0,position,now);
        this.timeline=timeline;
    }
    public void update(StudioSequence replacement,long now){
        advance(now);
        if(timeline==null || done() || phase!=Phase.PAUSED || armed || !timeline.id().equals(replacement.id())
            || !timeline.owner().equals(replacement.owner()) || replacement.revision()<=project.revision()
            || replacement.length()<=position || !java.util.Objects.equals(replacement.camera(),timeline.camera()))
            throw new IllegalStateException();
        var compiled=replacement.playback();
        if(!StudioAsset.manifest(project.scenes()).equals(StudioAsset.manifest(compiled.scenes())) || compiled.hasCommands())throw new IllegalStateException();
        project=compiled;
        timeline=replacement;
        if(waiting!=null)waiting=gateAt(position);
    }
    public record Action(UUID execution,UUID clip,int pass,StudioCommand command){}
    private final java.util.ArrayDeque<Action> pending=new java.util.ArrayDeque<>();
    private boolean armed;
    private long checkedThrough=-1;
    public void arm(){
        if(sequence!=0 || armed || position!=0 || index!=0)throw new IllegalStateException("Start a live show from the beginning");
        armed=true;
    }
    public boolean armed(){return armed;}
    public Action pollAction(){return pending.pollFirst();}
    private void collect(){
        if(!armed || position<=checkedThrough)return;
        long from=checkedThrough;
        checkedThrough=position;
        scene().cues().stream().filter(c->c.command()!=null && !Boolean.TRUE.equals(c.disabled())
                && c.start()>from && c.start()<=position)
            .sorted(java.util.Comparator.comparingInt(StudioProject.Cue::start))
            .forEach(c->pending.add(new Action(UUID.randomUUID(),c.id(),index,c.command())));
    }
    private StudioSequence.Gate waiting;
    public StudioSequence.Gate waiting(){return waiting;}
    public void release(long now){
        if(phase!=Phase.PAUSED || waiting==null)return;
        if(waiting.target()!=null){
            position=waiting.target();
            checkedThrough=Math.max(checkedThrough,position-1);
        }
        waiting=null;paused=0;anchor=now;phase=Phase.PLAYING;
    }
    private int index,pad;
    private long padTime,trigger,paused;
    private long anchor, position, sequence;
    private Phase phase = Phase.PLAYING;

    public StudioRun(StudioProject project, int index, int position, long now) {
        this.project = project;
        this.index = index;
        if(position<0 || position>=scene().length() || project.revision()==0) throw new IllegalArgumentException();
        this.position = position;
        anchor = now;
    }
    private StudioProject.Scene scene() { return project.scenes().get(index); }
    public boolean done() { return phase==Phase.FINISHED || phase==Phase.RESET; }
    private void next() {
        position = 0;pad=0;padTime=0;checkedThrough=-1;
        if(index+1 == project.scenes().size()) phase = Phase.FINISHED;
        else { index++; phase = Phase.PLAYING; }
    }
    private StudioSequence.Gate gateAt(long time){
        if(timeline!=null)for(var a:timeline.anchors())if(a.ms()==time)return a.gate();
        return null;
    }
    public void advance(long now) {
        if(phase==Phase.PAUSED)paused+=Math.max(0,now-anchor);
        else paused=0;
        if(phase==Phase.PAUSED && waiting!=null && waiting.condition()==StudioSequence.Condition.TIMER && paused>=waiting.value())release(now);
        if(pad!=0 && (phase==Phase.PLAYING || phase==Phase.WAITING || timeline!=null && phase==Phase.PAUSED)){
            padTime+=Math.max(0,now-anchor);
            if(padTime>=scene().length()){pad=0;padTime=0;}
        }
        if(phase==Phase.PLAYING) {
            long stop=timeline==null?Long.MAX_VALUE:timeline.next(position,true);
            position += Math.max(0,now-anchor);
            if(position>=stop && stop<scene().length()){
                position=stop;waiting=gateAt(stop);paused=0;
                phase=Phase.PAUSED;
            }
            collect();
            while(!done() && position>=scene().length()) {
                if(scene().manual()) {
                    position=scene().length();
                    phase=Phase.WAITING;
                    break;
                }
                long excess=position-scene().length();
                next();
                if(!done()){position=excess;collect();}
            }
        }
        anchor=now;
    }
    public void hold(long now) {
        advance(now);
        if(!done())phase=Phase.HOLD;
    }
    public void take(long now) {
        if(phase!=Phase.HOLD)throw new IllegalStateException();
        anchor=now;
        phase=position>=scene().length()?Phase.WAITING:Phase.PAUSED;
    }
    public enum MoveStatus { AVAILABLE, UNKNOWN, MOVED, BLOCKED }
    public record Move(UUID execution,UUID actor,StudioPoint target,MoveStatus status) {}
    private final java.util.Map<Integer,Move> moves=new java.util.HashMap<>();
    public MoveStatus moveStatus(){
        return moves.containsKey(index)?moves.get(index).status():MoveStatus.AVAILABLE;
    }
    public Move reserveMove(UUID expected,int pass,UUID actor,long now){
        advance(now);
        if(!run.equals(expected) || index!=pass || actor==null || scene().actorTarget()==null || done()
            || phase==Phase.HOLD || moves.containsKey(index))return null;
        var move=new Move(UUID.randomUUID(),actor,scene().actorTarget(),MoveStatus.UNKNOWN);
        moves.put(index,move);
        return move;
    }
    public void finishMove(Move move,boolean success){
        moves.replace(index,move,new Move(move.execution(),move.actor(),move.target(),success?MoveStatus.MOVED:MoveStatus.BLOCKED));
    }
    public void trigger(UUID expected,int pass,long previous,int slot,long now) {
        advance(now);
        if(!run.equals(expected) || index!=pass || trigger!=previous || done() || phase==Phase.HOLD)return;
        if(scene().cues().stream().noneMatch(c->c.pad()!=null && c.pad()==slot))return;
        trigger++;
        pad=slot;
        padTime=0;
    }
    public void control(UUID expected, int pass, String command, long now) {
        advance(now);
        if(!run.equals(expected) || done()) return;
        if(command.equals("stop")){pending.clear();phase=Phase.RESET;}
        else if(pass==index) switch(command) {
            case "pause" -> { if(phase==Phase.PLAYING) phase=Phase.PAUSED; }
            case "resume" -> { if(waiting!=null)release(now);else if(phase==Phase.PAUSED){phase=Phase.PLAYING;paused=0;} }
            case "previous","next" -> {
                if(timeline==null){if(command.equals("next"))next();break;}
                paused=0;waiting=null;
                position=command.equals("previous")?timeline.previous(position):timeline.next(position,false);
                checkedThrough=Math.max(checkedThrough,position-1);
                pad=0;padTime=0;
                phase=position>=scene().length()?Phase.FINISHED:Phase.PAUSED;
            }
            default -> throw new IllegalArgumentException();
        }
    }
    public Snapshot snapshot(long now) {
        advance(now);
        return new Snapshot(run,project.revision(),index,++sequence,phase,scene(),position,pad,padTime,trigger,paused);
    }
}
