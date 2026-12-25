package dev.abros.rivet.core;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class HudNoticeQueueTest {
 @Test void deadlineExpiresPausedWaitingAndDeferredNotices(){
  var q=new HudNoticeQueue();
  var a=new HudNoticeQueue.Notice("exp","notifications","","external","Title","Body",HudNoticeQueue.Priority.ORDINARY,"",100);
  q.add(a,1,1);q.advance(2,1,false);assertTrue(q.advance(100,1,false).isEmpty());
  assertFalse(q.add(a,101,1));
  q.clear();q.add(a,1,1);var shown=q.advance(1,1,true).getFirst();assertTrue(q.defer(shown,2,60000));assertTrue(q.advance(60003,1,true).isEmpty());
  q.clear();q.add(notice("blocker","",HudNoticeQueue.Priority.IMPORTANT),1,1);q.add(a,2,1);assertTrue(q.advance(10000,1,true).isEmpty());
 }

 private HudNoticeQueue.Notice notice(String id,String target,HudNoticeQueue.Priority priority){return new HudNoticeQueue.Notice(id,"events",target,"reminder","Событие","Через 10 минут",priority);}
 @Test void expiresWithoutReadAndDoesNotReplayDuplicates(){var q=new HudNoticeQueue();q.add(notice("1","a",HudNoticeQueue.Priority.ORDINARY),0,2);var e=q.advance(0,2,true).getFirst();assertEquals(1,e.remaining(0));assertTrue(q.advance(6000,2,true).isEmpty());q.add(notice("1","a",HudNoticeQueue.Priority.ORDINARY),7000,2);assertTrue(q.advance(7000,2,true).isEmpty());}
 @Test void mergesObjectEventsAndDismissReturnsAllIds(){var q=new HudNoticeQueue();q.add(notice("1","a",HudNoticeQueue.Priority.ORDINARY),0,2);q.add(notice("2","a",HudNoticeQueue.Priority.ORDINARY),1,2);var e=q.advance(1,2,true).getFirst();assertEquals(2,e.count());assertEquals(java.util.List.of("1","2"),q.dismiss(e));assertTrue(q.advance(1,2,true).isEmpty());}
 @Test void urgentBypassesQueueAndDisplacedToastGetsFullDuration(){var q=new HudNoticeQueue();q.add(notice("1","a",HudNoticeQueue.Priority.ORDINARY),0,1);q.add(notice("2","b",HudNoticeQueue.Priority.ORDINARY),1,1);q.add(notice("3","c",HudNoticeQueue.Priority.URGENT),2,1);assertEquals("3",q.advance(2,1,true).getFirst().notice().id());assertEquals("1",q.advance(9002,1,true).getFirst().notice().id());assertEquals(1,q.advance(9002,1,true).getFirst().remaining(9002));}
 @Test void pausedMenuDoesNotConsumeLifetime(){var q=new HudNoticeQueue();q.add(notice("1","a",HudNoticeQueue.Priority.ORDINARY),0,2);q.advance(1000,2,false);var e=q.advance(21000,2,true).getFirst();assertEquals(5/6d,e.remaining(21000),.001);}
 @Test void burstsStayBoundedAndSummarizeOverflow(){var q=new HudNoticeQueue();for(int i=0;i<100;i++)q.add(notice(""+i,""+i,HudNoticeQueue.Priority.ORDINARY),0,2);boolean summary=false;for(int n=1;n<25;n++){var entries=q.advance(n*6000,2,true);assertTrue(entries.size()<=2);summary|=entries.stream().anyMatch(e->e.notice().event().equals("summary"));}assertTrue(summary);}
 @Test void urgentFloodIsBoundedAndDuplicateDoesNotRequestSound(){var q=new HudNoticeQueue();for(int i=0;i<1000;i++)assertTrue(q.add(notice(""+i,""+i,HudNoticeQueue.Priority.URGENT),0,1));assertFalse(q.add(notice("999","999",HudNoticeQueue.Priority.URGENT),0,1));int shown=0;for(int t=0;t<40;t++)shown+=q.advance(t*9000,1,true).size();assertTrue(shown<=34,"Urgent displacement must not grow waiting queue");}

 @Test void newMessageAtExpiryGetsItsOwnLifetime(){
  var q=new HudNoticeQueue();
  q.add(notice("1","group",HudNoticeQueue.Priority.ORDINARY),0,1);
  q.add(notice("2","group",HudNoticeQueue.Priority.ORDINARY),6000,1);
  var shown=q.advance(6001,1,true).getFirst();
  assertEquals(java.util.List.of("2"),shown.ids());
  assertEquals(1,shown.age(6001));
 }
 @Test void urgentUpdateBreaksDeferralWithoutReplayingIt(){
  var q=new HudNoticeQueue();
  q.add(notice("1","group",HudNoticeQueue.Priority.ORDINARY),0,1);
  assertTrue(q.defer(q.advance(1,1,true).getFirst(),1,60000));
  q.add(notice("2","group",HudNoticeQueue.Priority.URGENT),100,1);
  assertEquals(java.util.List.of("1","2"),q.dismiss(q.advance(100,1,true).getFirst()));
  assertTrue(q.advance(60002,1,true).isEmpty());
 }
 @Test void distinctRoutesWithDelimitersDoNotMerge(){
  var q=new HudNoticeQueue();
  q.add(new HudNoticeQueue.Notice("1","app","a|b","c","first","",HudNoticeQueue.Priority.ORDINARY),0,2);
  q.add(new HudNoticeQueue.Notice("2","app","a","b|c","second","",HudNoticeQueue.Priority.ORDINARY),1,2);
  assertEquals(2,q.advance(2,2,true).size());
 }

 @Test void urgentArrivalDoesNotReviveExpiredToast(){
  var q=new HudNoticeQueue();
  q.add(notice("1","old",HudNoticeQueue.Priority.ORDINARY),0,1);
  q.add(notice("2","new",HudNoticeQueue.Priority.URGENT),6000,1);
  assertEquals(java.util.List.of("2"),q.dismiss(q.advance(6001,1,true).getFirst()));
  assertTrue(q.advance(6002,1,true).isEmpty());
 }
}
