package dev.abros.rivet.core;

/** A preview range is local to the editor and cannot advance into the next scene. */
public record StudioRange(int start,int end,boolean repeat) {
    public StudioRange {
        if(start<0 || end<=start || end>StudioSequence.MAX_TIME)throw new IllegalArgumentException();
    }
    public int position(long elapsed) {
        long offset=Math.max(0,elapsed);
        return start+(int)(repeat?offset%(end-start):Math.min(end-start,offset));
    }
    public boolean finished(long elapsed) {return !repeat && elapsed>=end-start;}
}
