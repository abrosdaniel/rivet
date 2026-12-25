package dev.abros.rivet.core;

import java.util.*;

/** Deterministic delivery queue. Expiration is presentation only and never marks notices read. */
public final class HudNoticeQueue {
 public enum Priority { ORDINARY, IMPORTANT, URGENT }
 public record Notice(String id,String section,String target,String event,String title,String body,Priority priority,String group,long deadline) {
  public Notice(String id,String section,String target,String event,String title,String body,Priority priority,String group){this(id,section,target,event,title,body,priority,group,0);}
  public Notice(String id,String section,String target,String event,String title,String body,Priority priority){this(id,section,target,event,title,body,priority,"");}
  public String mergeKey(){return section+"|"+target+"|"+event+"|"+group;}
 }
 public static final class Entry {
  private Notice notice;private final LinkedHashSet<String> ids=new LinkedHashSet<>();private long start=-1;private int count=1;
  Entry(Notice notice){this.notice=notice;if(!notice.id().isEmpty())ids.add(notice.id());}
  public Notice notice(){return notice;} public List<String> ids(){return List.copyOf(ids);} public int count(){return count;}
  public long duration(){return notice.event().equals("studioPreparing")?Long.MAX_VALUE:notice.priority()==Priority.ORDINARY?6000:9000;}
  public double remaining(long now){return start<0?1:Math.max(0,1-(now-start)/(double)duration());}
  public long age(long now){return start<0?0:Math.max(0,now-start);}
 }
 private final List<Entry> visible=new ArrayList<>();private final Deque<Entry> waiting=new ArrayDeque<>();private final LinkedHashSet<String> seen=new LinkedHashSet<>();private record Deferred(Entry entry,long due){}
 private final List<Deferred> deferred=new ArrayList<>();private int overflow;private long pausedAt=-1;
 private Entry pinned;
 public void pin(Notice n,long now){
  if(n==null){pinned=null;return;}
  if(pinned==null){pinned=new Entry(n);pinned.start=now;}else pinned.notice=n;
 }
 public List<Entry> withPinned(long now,int limit,boolean showing){
  if(pinned!=null && pinned.notice.deadline()>0 && now>=pinned.notice.deadline())pinned=null;
  if(pinned==null || !showing || limit<1)return advance(now,limit,showing);
  var others=advance(now,Math.max(1,limit-1),limit>1);
  var entries=new ArrayList<Entry>();entries.add(pinned);
  if(limit>1)entries.addAll(others);
  return List.copyOf(entries);
 }
 /** Stable membership in delivery order, including deferred notices. */
 public List<Entry> pending(){
  var entries=new ArrayList<>(visible);
  entries.addAll(waiting);
  for(var item:deferred)entries.add(item.entry());
  return List.copyOf(entries);
 }
 public void clear(){pinned=null;visible.clear();waiting.clear();deferred.clear();seen.clear();overflow=0;pausedAt=-1;}
 public boolean add(Notice notice,long now,int limit){
  if(notice.deadline()>0&&now>=notice.deadline())return false;
  limit=Math.clamp(limit,1,5);
  if(!notice.id().isEmpty()&&!seen.add(notice.id()))return false;while(seen.size()>512)seen.remove(seen.iterator().next());
  // Never requeue a finished toast when an urgent message takes its slot.
  visible.removeIf(e->expired(e,now) || (pausedAt<0 && e.age(now)>=e.duration()));
  if(!notice.target().isEmpty()){
   for(var entry:visible)if(matches(entry,notice,now)){
    merge(entry,notice);entry.start=now;
    if(notice.priority()==Priority.URGENT){visible.remove(entry);visible.addFirst(entry);}
    return true;
   }
   for(var entry:waiting)if(matches(entry,notice,now)){
    merge(entry,notice);
    if(notice.priority()==Priority.URGENT){waiting.remove(entry);promote(entry,now,limit);}
    return true;
   }
   for(var it=deferred.iterator();it.hasNext();){
    var entry=it.next().entry();
    if(!matches(entry,notice,now))continue;
    merge(entry,notice);
    if(notice.priority()==Priority.URGENT){it.remove();promote(entry,now,limit);}
    return true;
   }
  }
  var entry=new Entry(notice);
  if(notice.priority()==Priority.URGENT)promote(entry,now,limit);
  else if(waiting.size()<32)waiting.addLast(entry);
  else overflow++;
  advance(now,limit,pausedAt<0);return true;
 }
 private static boolean matches(Entry entry,Notice notice,long now){
  var previous=entry.notice;
  return !expired(entry,now) && entry.ids.size()<128 &&
      previous.target().equals(notice.target()) && previous.section().equals(notice.section()) &&
      previous.event().equals(notice.event()) && previous.group().equals(notice.group());
 }
 private static void merge(Entry entry,Notice notice){
  entry.notice=notice;entry.count++;
  if(!notice.id().isEmpty())entry.ids.add(notice.id());
 }
 private void promote(Entry entry,long now,int limit){
  if(visible.size()>=limit){var displaced=visible.removeLast();displaced.start=-1;requeue(displaced);}
  entry.start=now;visible.addFirst(entry);
 }
 private static boolean expired(Entry entry,long now){return entry.notice.deadline()>0&&now>=entry.notice.deadline();}
 private void requeue(Entry entry){if(waiting.size()>=32){waiting.removeLast();overflow++;}waiting.addFirst(entry);}
 public List<Entry> advance(long now,int limit,boolean showing){
  visible.removeIf(e->expired(e,now));waiting.removeIf(e->expired(e,now));deferred.removeIf(d->expired(d.entry(),now));for(var it=deferred.iterator();it.hasNext();){var d=it.next();if(d.due()<=now&&waiting.size()<32){d.entry().start=-1;waiting.addLast(d.entry());it.remove();}}limit=Math.max(1,Math.min(5,limit));if(!showing){if(pausedAt<0)pausedAt=now;return List.copyOf(visible);}if(pausedAt>=0){for(var e:visible)if(e.start>=0)e.start+=now-Math.max(pausedAt,e.start);pausedAt=-1;}visible.removeIf(e->e.start>=0&&now-e.start>=e.duration());while(visible.size()>limit){var e=visible.remove(visible.size()-1);e.start=-1;requeue(e);}if(showing)while(visible.size()<limit&&!waiting.isEmpty()){var e=waiting.removeFirst();e.start=now;visible.add(e);}if(showing&&visible.size()<limit&&waiting.isEmpty()&&overflow>0){var e=new Entry(new Notice("","notifications","","summary",dev.abros.rivet.core.Messages.text("rivet.ui.more_279163c9")+overflow+dev.abros.rivet.core.Messages.text("rivet.core.notifications_41349902"),dev.abros.rivet.core.Messages.text("rivet.core.open_notification_center_90769428"),Priority.ORDINARY));overflow=0;e.start=now;visible.add(e);}return List.copyOf(visible);}
 public boolean defer(Entry entry,long now,long delay){if(delay<60000||delay>86400000||deferred.size()>=32||entry.notice.priority()==Priority.URGENT)return false;if(!visible.remove(entry)&&!waiting.remove(entry))return false;entry.start=-1;deferred.add(new Deferred(entry,now+delay));return true;}
 public List<String> dismiss(Entry entry){visible.remove(entry);waiting.remove(entry);return entry.ids();}
}
