package dev.abros.rivet.core;
import com.google.gson.*;
final class NoticeActions {
 static JsonObject apply(PgDatabase db,CommunityStore store,CommunityStore.Actor actor,JsonObject input)throws Exception {
  long id=input.get("id").getAsLong();JsonObject notice=new NotificationStore(db).owned(actor.id(),id);
  String section=Json.opt(notice,"routeSection",Json.opt(notice,"section","")),target=Json.opt(notice,"routeId",Json.opt(notice,"target",""));
  store.modules().require(section);
  if(!section.equals("groups")||!Json.opt(notice,"event","").equals("invite"))throw new CommunityFailure(CommunityFailure.Code.FORBIDDEN,Messages.text("rivet.core.quick_action_unavailable_e3aeeebd"));
  var document=store.get(target,true);var command=new JsonObject();command.addProperty("id",target);command.addProperty("section",section);command.addProperty("op","invitation");command.addProperty("accept",true);command.add("revision",document.get("revision"));
  store.execute(actor,command,"invitation",section);store.readNotice(actor.id(),Long.toString(id),true);
  var out=new JsonObject();out.addProperty("kind","community");out.addProperty("request",Json.opt(input,"request",""));out.addProperty("noticeActionApplied",true);return out;
 }
 private NoticeActions(){}
}
