package dev.abros.rivet.client;
import com.google.gson.*;
import dev.abros.rivet.core.*;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
final class AdminDashboardScreen extends ScrollScreen implements CommunityScreen.Receiver {
 static String packSummary(JsonObject data){return Client.text(switch(Json.opt(data,"packStatus","")){case "published"->"builder.status.published";case "unpublished"->"builder.status.unpublished";case "invalid"->"builder.status.invalid";case "disabled"->"builder.status.disabled";default->"ui.no_data_d0dd940c";});}
 private long adapterRevision=-1;
 private final Screen parent;private final RequestSession session=new RequestSession();private JsonObject data=new JsonObject();private boolean busy,loaded,technical;private String notice="";private Button refresh;
 AdminDashboardScreen(Screen parent){this(parent,false);}
 AdminDashboardScreen(Screen parent,boolean technical){super(Component.literal(technical?Client.text("ui.rivet_diagnostics_90b76ce8"):Client.text("ui.report_summary_3bf9d46e")));this.parent=parent;this.technical=technical;}
 private final java.util.List<String> lines=new java.util.ArrayList<>();
 private int top(){return UiDialog.top(height,340);}private int bottom(){return height-top();}private int w(){return Math.min(440,width-32);}private int x(){return (width-w())/2;}
 private void load(){if(busy)return;var j=new JsonObject();j.addProperty("action","adminDashboard");busy=true;if(refresh!=null)refresh.active=false;notice=Client.text("ui.updating_summary_e06b0a85");ServerMenuClient.request(session.begin(j,false,System.currentTimeMillis()));}
 private void appendQueueDiagnostics(){
  if(!technical||!data.has("queues"))return;
  var queues=data.getAsJsonObject("queues");
  for(String lane:java.util.List.of("WRITE","CONTROL","READ")){
   if(!queues.has(lane))continue;
   var queue=queues.getAsJsonObject(lane);
   String label=Client.text(switch(lane){case "WRITE"->"ui.write_queue_2cbcf85a";case "READ"->"ui.read_queue_5fbe4d83";default->"ui.queue.control";});
   String text=String.format(java.util.Locale.ROOT,Client.text("ui.queue.runtime"),label,
    queue.get("active").getAsInt(),queue.get("queued").getAsInt(),queue.get("capacity").getAsInt(),queue.get("rejected").getAsLong());
   for(var line:font.getSplitter().splitLines(text,w()-16,net.minecraft.network.chat.Style.EMPTY))lines.add(line.getString());
   if(queue.has("oldestAgeMillis")&&queue.get("queued").getAsInt()>0){
    String age=Client.tr("ui.queue.oldest",queue.get("oldestAgeMillis").getAsLong()).getString();
    for(var line:font.getSplitter().splitLines(age,w()-16,net.minecraft.network.chat.Style.EMPTY))lines.add(line.getString());
   }
  }
 }
 private void appendOutboxDiagnostics(){
  if(!technical||!data.has("outbox"))return;
  var outbox=data.getAsJsonObject("outbox");
  if(outbox.has("pending")&&outbox.has("oldestAgeMillis")){
  String text=String.format(java.util.Locale.ROOT,Client.text("ui.outbox.pending"),outbox.get("pending").getAsLong(),outbox.get("oldestAgeMillis").getAsLong()/1000);
  for(var line:font.getSplitter().splitLines(text,w()-16,net.minecraft.network.chat.Style.EMPTY))lines.add(line.getString());
  }
  if(outbox.has("delivery")){
   var delivery=outbox.getAsJsonObject("delivery");
   String detail=Client.tr("ui.outbox.delivery",delivery.get("coalesced").getAsLong(),delivery.get("failed").getAsLong()).getString();
   for(var line:font.getSplitter().splitLines(detail,w()-16,net.minecraft.network.chat.Style.EMPTY))lines.add(line.getString());
  }
 }
 private void appendPasswordDiagnostics(){
  if(!technical||!data.has("passwordWork"))return;
  var work=data.getAsJsonObject("passwordWork");
  String text=String.format(java.util.Locale.ROOT,Client.text("ui.auth.password_work"),work.get("active").getAsInt(),work.get("capacity").getAsInt(),work.get("waiting").getAsInt(),work.get("rejected").getAsLong());
  for(var line:font.getSplitter().splitLines(text,w()-16,net.minecraft.network.chat.Style.EMPTY))lines.add(line.getString());
 }
 private void appendTradeDiagnostics(){
  if(!technical||!data.has("trade")||!data.get("trade").isJsonObject())return;
  var trade=data.getAsJsonObject("trade");
  var suppliedState=trade.get("state");
  String state=switch(suppliedState!=null&&suppliedState.isJsonPrimitive()&&suppliedState.getAsJsonPrimitive().isString()?suppliedState.getAsString():""){
   case "READY"->"ready";case "BUSY"->"busy";case "STOPPING"->"stopping";
   case "FAILED"->"failed";case "RECOVERING"->"recovering";default->"unavailable";
  };
  appendDiagnosticLine(Client.text("ui.trade.health."+state));
  if(trade.has("queue")&&trade.get("queue").isJsonObject()
    &&diagnosticCounters(trade.getAsJsonObject("queue"),"active","queued","capacity","rejected")){
   var queue=trade.getAsJsonObject("queue");
   appendDiagnosticLine(String.format(java.util.Locale.ROOT,Client.text("ui.queue.runtime"),"Trade",
    queue.get("active").getAsLong(),queue.get("queued").getAsLong(),queue.get("capacity").getAsLong(),queue.get("rejected").getAsLong()));
  }
  if(diagnosticCounters(trade,"diskCheckedAt","journalBytes","checkpointBytes","usableBytes")){
   appendDiagnosticLine(Client.tr("ui.trade.health.disk",trade.get("journalBytes").getAsLong()/1048576,
    trade.get("checkpointBytes").getAsLong()/1048576,trade.get("usableBytes").getAsLong()/1048576,
    Math.max(0,System.currentTimeMillis()-trade.get("diskCheckedAt").getAsLong())/1000).getString());
   var lowSpace=trade.get("lowSpace");
   if(lowSpace!=null&&lowSpace.isJsonPrimitive()&&lowSpace.getAsJsonPrimitive().isBoolean()&&lowSpace.getAsBoolean())appendDiagnosticLine(Client.text("ui.trade.health.low_space"));
  }
 }
 private static boolean diagnosticCounters(JsonObject values,String... keys){
  for(String key:keys){
   var value=values.get(key);
   if(value==null||!value.isJsonPrimitive()||!value.getAsJsonPrimitive().isNumber())return false;
   try{if(value.getAsBigDecimal().longValueExact()<0)return false;}catch(ArithmeticException|NumberFormatException invalid){return false;}
  }
  return true;
 }
 private void appendDiagnosticLine(String text){
  for(var line:font.getSplitter().splitLines(text,w()-16,net.minecraft.network.chat.Style.EMPTY))lines.add(line.getString());
 }
 private static String adapterCheck(JsonObject adapter){
  long at=adapter.has("lastCheckAt")?adapter.get("lastCheckAt").getAsLong():0;
  String when=at>0?java.time.Instant.ofEpochMilli(at).atZone(AccessibilityScreen.zone()).format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss")):"—";
  return Client.tr("ui.adapter.checked_at",when).getString();
 }
 @Override protected void init(){if(technical&&ServerMenuClient.may("rivet.diagnostics")&&ServerMenuClient.supports("spark-diagnostics"))addRenderableWidget(UiActions.button(Component.literal("spark…"),UiActions.Tone.NORMAL,"",b->minecraft.setScreen(new SparkDiagnosticsScreen(this))).bounds(x()+w()-104,top()+8,96,20).build());lines.clear();if(technical){if(data.has("databaseHealthy")){if(data.get("databaseHealthy").getAsBoolean()){lines.add(Client.text("ui.database_available_ceecbe54")+(data.has("databaseLatencyMs")?data.get("databaseLatencyMs").getAsString():"0")+Client.text("ui.ms_5160aea6"));lines.add(Client.text("ui.the_server_checked_the_connection_and_76bc7784"));}else lines.add(Client.text("ui.database_unavailable"));}if(technical&&data.has("databaseDetailsUnavailable"))lines.add(Client.text("ui.database_details_unavailable"));if(data.has("packStatus"))lines.add(packSummary(data));else if(data.has("packReady")&&data.get("packReady").getAsBoolean())lines.add(Client.text("ui.server_pack_published_61fe04ab"));if(data.has("storageQueue")){int write=data.get("storageQueue").getAsInt(),read=data.get("readQueue").getAsInt();lines.add(write+read==0?Client.text("ui.queues_are_clear_3890c431"):write+read<20?Client.text("ui.requests_pending_normal_load_f79df680"):Client.text("ui.queues_are_growing_check_load_and_e13c489d"));}if(data.has("recentErrors")&&!data.getAsJsonArray("recentErrors").isEmpty())lines.add(Client.text("ui.open_the_server_log_for_error_b2afcd19"));}if(Json.opt(ServerMenuClient.moderationVote,"status","").equals("open"))lines.add(Client.text("ui.punishment_vote_in_progress_723fc8dd"));for(String key:java.util.List.of("restartAt","maintenanceUntil"))if(data.has(key)&&data.get(key).getAsLong()>System.currentTimeMillis())lines.add((key.equals("restartAt")?Client.text("ui.restart_in_6db7370b"):Client.text("ui.maintenance_remaining_c21407ae"))+Math.max(1,(data.get(key).getAsLong()-System.currentTimeMillis())/60000)+Client.text("ui.min_2190bd44"));if(technical&&data.has("retention")){var retention=data.getAsJsonObject("retention");lines.add(Client.text("ui.scheduled_cleanup_entry_count_38f9440d"));lines.add(Client.text("ui.reports_69360bca")+retention.get("reports")+Client.text("ui.trash_0282fef2")+retention.get("trash")+Client.text("ui.log_dea62727")+retention.get("audit"));}if(technical&&data.has("recentErrors")){var errors=data.getAsJsonArray("recentErrors");lines.add(Client.text("ui.recent_errors_cd02716a")+errors.size());for(var error:errors){var e=error.getAsJsonObject();String text=Json.opt(e,"operation","")+" · "+Json.opt(e,"type","");for(var line:font.getSplitter().splitLines(text,w()-16,net.minecraft.network.chat.Style.EMPTY))lines.add(line.getString());}}if(technical){var adapters=ServerMenuClient.state.getAsJsonArray("adapters");if(adapters!=null)for(var item:adapters){var a=item.getAsJsonObject();String summary=Json.opt(a,"id","")+" · "+Json.opt(a,"version","")+" · "+Json.opt(a,"status","");String detail="API: "+Json.opt(a,"api","");for(String line:java.util.List.of(summary,detail,adapterCheck(a),Client.text("ui.adapter.verification_scope"),Client.text("ui.features_115114b0")+(a.has("capabilities")?a.get("capabilities").toString():"—"),Client.text("ui.reason_aad11bf4")+Json.opt(a,"reason","—")))for(var wrapped:font.getSplitter().splitLines(line,w()-16,net.minecraft.network.chat.Style.EMPTY))lines.add(wrapped.getString());}for(String line:ClientCompatibilityRegistry.status().split("\n"))for(var wrapped:font.getSplitter().splitLines(line,w()-16,net.minecraft.network.chat.Style.EMPTY))lines.add(wrapped.getString());}appendQueueDiagnostics();appendOutboxDiagnostics();appendPasswordDiagnostics();appendTradeDiagnostics();if(lines.isEmpty())lines.add(technical?Client.text("ui.no_additional_data_2b227cbe"):Client.text("ui.assign_an_owner_reply_to_the_0980a07f"));scrollArea(lines.size(),new dev.abros.rivet.core.NativeLayout.Box(x(),top()+(technical?166:156),Math.max(0,w()),Math.max(0,(bottom()-66)-(top()+(technical?166:156)))),18);if(!technical){addRenderableWidget(UiActions.button(Client.tr("ui.report_queue_459f8424"),UiActions.Tone.NORMAL,"",b->FeatureListScreen.open(this,"reports")).bounds(x()+8,top()+104,148,20).build()).active=ServerMenuClient.may("rivet.reports");addRenderableWidget(UiActions.button(Client.tr("ui.technical_details_22dd9462"),UiActions.Tone.NORMAL,"",b->minecraft.setScreen(new ChoicePopup(this,Client.text("ui.summary_contents_62d31bfd"),java.util.List.of(Client.text("ui.general_e2195f85"),Client.text("ui.technical_details_eb9f6ce5")),n->{technical=n==1;resetScroll();rebuildWidgets();},b).current(technical?1:0))).bounds(x()+8,top()+130,148,20).build());}refresh=UiPageFooter.fit(new dev.abros.rivet.core.NativeLayout.Box(x()+8,bottom()-28,w()-16,20)).start(UiActions.Command.REFRESH,this::addRenderableWidget,this::load);refresh.active=!busy;UiActions.close(new dev.abros.rivet.core.NativeLayout.Box(x()+w()-104,bottom()-28,96,20),this::addRenderableWidget,this::onClose);if(!loaded){loaded=true;load();}}
 public void receiveCommunity(JsonObject j){if(!session.receive(j))return;busy=false;if(j.has("error"))notice=Json.opt(j,"text",Client.text("ui.no_data_d0dd940c"));else{notice="";boolean changed=!UiPayload.same(data,j);data=AdminDashboardView.filter(j,ServerMenuClient.dashboardAccess());if(!changed){if(refresh!=null)refresh.active=true;return;}}rebuildWidgets();}
 @Override public void tick(){var allowed=AdminDashboardView.filter(data,ServerMenuClient.dashboardAccess());if(!allowed.equals(data)){data=allowed;rebuildWidgets();}long revision=ClientCompatibilityRegistry.revision()+(ServerMenuClient.state.has("adapters")?ServerMenuClient.state.get("adapters").hashCode():0);if(adapterRevision!=revision){adapterRevision=revision;rebuildWidgets();}if(!ServerMenuClient.admin()){onClose();return;}if(session.timeout(System.currentTimeMillis())){busy=false;notice=Client.text("ui.no_response_refresh_the_data_ef7d1649");rebuildWidgets();}}
 @Override public void renderBackground(GuiGraphics g,int mx,int my,float d){UiDialog.draw(g,width,w(),top(),bottom());}
 @Override public void render(GuiGraphics g,int mx,int my,float d){UiDialog.render(parent,this,g,d,()->{super.render(g,mx,my,d);UiHeading.dialog(g,font,title,x(),top(),w());String[] keys=technical?new String[]{"recentErrors","storageQueue","readQueue"}:new String[]{"openReports","unassignedReports","highReports"},labels=technical?new String[]{Client.text("ui.recent_errors_366f9b92"),Client.text("ui.write_queue_2cbcf85a"),Client.text("ui.read_queue_5fbe4d83")}:new String[]{Client.text("ui.open_89d58c50"),Client.text("ui.unassigned_72af7971"),Client.text("ui.high_priority_9ad02c50")};int tile=(w()-24)/3;for(int i=0;i<3;i++){int left=x()+8+i*(tile+4);UiKit.plate(g,left,top()+38,tile,56,UiKit.surface(UiKit.Surface.CONTROL));Ui.text(g,font,UiKit.fit(font,labels[i],tile-12),left+6,top()+46,UiKit.muted(),false);Ui.text(g,font,data.has(keys[i])?keys[i].equals("recentErrors")?Integer.toString(data.getAsJsonArray(keys[i]).size()):data.get(keys[i]).getAsString():"…",left+6,top()+66,i==2?UiPalette.color(0xFFEF7777):UiKit.accent(),false);}if(technical&&data.has("latencyHistory"))drawLatency(g);for(int n=firstRow;n<Math.min(lines.size(),firstRow+visibleRows);n++)Ui.text(g,font,lines.get(n),x()+8,top()+(technical?166:156)+(n-firstRow)*18,UiPalette.color(0xD7E2EC));Ui.status(g,font,notice,x()+8,bottom()-60,w()-16,bottom()-34);});}
 private void drawLatency(GuiGraphics g){var values=data.getAsJsonArray("latencyHistory");int left=x()+8,top=top()+104,wide=w()-24,h=44;UiKit.plate(g,left,top,wide,h,UiPalette.inputSurface());long maximum=1;for(var e:values)maximum=Math.max(maximum,e.getAsJsonObject().get("totalMs").getAsLong());for(int i=0;i<values.size();i++){var row=values.get(i).getAsJsonObject();int px=left+2+i*Math.max(1,wide-4)/Math.max(1,values.size()),bw=Math.max(1,(wide-4)/Math.max(1,values.size()));int full=(int)(row.get("totalMs").getAsLong()*32/maximum),db=(int)(row.get("databaseMs").getAsLong()*32/maximum);g.fill(px,top+34-full,Math.min(left+wide-2,px+bw),top+34,UiKit.accent());g.fill(px,top+34-db,Math.min(left+wide-2,px+bw),top+34,UiPalette.color(0xFF82B6F2));}Ui.text(g,font,UiKit.fit(font,Client.text("ui.rivet_db_10_min_max_4970b9e1")+maximum+Client.text("ui.ms_5160aea6"),wide),left,top+48,UiKit.muted(),false);}
 @Override public void onClose(){session.cancel();minecraft.setScreen(parent);}
 @Override public boolean isPauseScreen(){return false;}
}
