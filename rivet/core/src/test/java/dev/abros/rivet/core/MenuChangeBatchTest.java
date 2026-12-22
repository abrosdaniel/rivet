package dev.abros.rivet.core;
import com.google.gson.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class MenuChangeBatchTest {
 private static JsonObject event(String topic,String id,String owner){var e=new JsonObject();e.addProperty("topic",topic);e.addProperty("entity",id);e.addProperty("recipient",owner);return e;}
 @Test void notificationBurstStaysAddressedAndNeverResetsMap(){
  var events=new JsonArray();for(int i=0;i<100;i++)events.add(event("notifications","note"+i,"user"));events.add(event("groups","private","other"));
  var hints=MenuChangeBatch.hints(events,"user","notifications","");assertEquals(1,hints.size());assertEquals("notifications",Json.str(hints.getFirst(),"section"));assertFalse(MenuChangeHint.territories(hints.getFirst()));assertFalse(MenuChangeHint.activities(hints.getFirst()));assertTrue(MenuChangeBatch.hints(events,"other","notifications","").isEmpty());
 }
 @Test void homeGroupsTopicsSeparatelyAndGlobalChangesReachDetails(){
  var events=new JsonArray();events.add(event("groups","g",""));events.add(event("events","e",""));events.add(event("groups","g",""));
  assertEquals(1,MenuChangeBatch.hints(events,"user","home","").size());assertEquals(1,MenuChangeBatch.hints(events,"user","groups","g").size());assertTrue(MenuChangeBatch.hints(events,"user","groups","different").isEmpty());
  events.add(event("groups","",""));var detail=MenuChangeBatch.hints(events,"user","groups","different");assertEquals(1,detail.size());assertEquals("",Json.str(detail.getFirst(),"id"));
 }
 @Test void hudReceivesActiveChangesAndIgnoresRetiredTopics(){
  var events=new JsonArray();events.add(event("groups","g","user"));events.add(event("notifications","own","user"));events.add(event("tasks","t","user"));events.add(event("storage","s","user"));events.add(event("notifications","n","other"));events.add(event("chat","c","user"));
  var hints=MenuChangeBatch.hudHints(events,"user");assertEquals(2,hints.size());assertTrue(hints.stream().allMatch(MenuChangeHint::hud));
  assertTrue(MenuChangeBatch.hudHints(events,"unrelated").isEmpty());
 }
 @Test void reportsRequireCurrentStaffAccessAndPersonalHintsStayAddressed(){
  var events=new JsonArray();events.add(event("reports","",""));events.add(event("myReports","","owner"));
  assertTrue(MenuChangeBatch.hints(events,"stranger","reports","",false).isEmpty());
  assertTrue(MenuChangeBatch.hints(events,"stranger","home","",false).isEmpty());
  assertTrue(MenuChangeBatch.hints(events,"stranger","myReports","",false).isEmpty());
  assertEquals(1,MenuChangeBatch.hints(events,"staff","reports","",true).size());
  assertEquals(1,MenuChangeBatch.hints(events,"staff","home","",true).size());
  var own=MenuChangeBatch.hints(events,"owner","myReports","",false);assertEquals(1,own.size());assertEquals("",Json.str(own.getFirst(),"id"));
  assertTrue(MenuChangeBatch.hudHints(events,"owner").isEmpty());
  assertFalse(own.toString().contains("owner"));
 }
}
