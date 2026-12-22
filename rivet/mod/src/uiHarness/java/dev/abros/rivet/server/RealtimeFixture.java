package dev.abros.rivet.server;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
/** Real committed notifications; only present in the isolated harness source set. */
@EventBusSubscriber(modid="rivet")
public final class RealtimeFixture {
 @SubscribeEvent public static void commands(net.neoforged.neoforge.event.RegisterCommandsEvent event){
  if(!"true".equals(System.getenv("RIVET_REALTIME_FIXTURE")))return;
  event.getDispatcher().register(Commands.literal("realtimeFixture").requires(s->s.hasPermission(4))
   .then(Commands.literal("seed").executes(c->write(c.getSource().getPlayerOrException(),20)))
   .then(Commands.literal("change").executes(c->write(c.getSource().getPlayerOrException(),1)))
   .then(Commands.literal("burst").executes(c->write(c.getSource().getPlayerOrException(),600)))
   .then(Commands.literal("producerBurst").executes(c->write(c.getSource().getPlayerOrException(),5000)))
   .then(Commands.literal("controlOn").executes(c->control(c.getSource().getPlayerOrException(),true)))
   .then(Commands.literal("controlOff").executes(c->control(c.getSource().getPlayerOrException(),false)))
   .then(Commands.literal("apiChat").executes(c->chat(c.getSource().getPlayerOrException()))));
 }
 private static int control(net.minecraft.server.level.ServerPlayer player,boolean enabled){
  var database=ServerDatabase.get();var store=ServerFeatures.communityStore();String actor=player.getStringUUID();
  ServerFeatures.control(()->{try{database.transaction(()->{
   var api=new dev.abros.rivet.core.ApiServerControl(database,store);var state=api.read();var query=new com.google.gson.JsonObject();
   query.addProperty("enabled",enabled);query.addProperty("minutes",0);query.addProperty("reason","revision fixture");
   api.change(actor,"maintenance","\""+state.get("revision").getAsString()+"\"",query);return null;
  });}catch(Exception failure){System.out.println("RIVET_REALTIME_SERVER_FAILED control");failure.printStackTrace();}});return 1;
 }
 private static int chat(net.minecraft.server.level.ServerPlayer player){
  var database=ServerDatabase.get();var store=ServerFeatures.communityStore();var settings=ServerDatabase.settings();
  var actor=new dev.abros.rivet.core.CommunityStore.Actor(player.getStringUUID(),player.getGameProfile().getName(),false,false);
  ServerFeatures.storage(()->{try{database.transaction(()->{
   var api=new dev.abros.rivet.core.api.ApiChat(database,store,settings,id->java.util.List.of());var query=new com.google.gson.JsonObject();
   query.addProperty("channel","global");query.addProperty("text","RIVET_SCOPED_CHAT_DELIVERY");api.send(actor,"realtime",query);return null;
  });}catch(Exception failure){System.out.println("RIVET_REALTIME_SERVER_FAILED chat");failure.printStackTrace();}});return 1;
 }
 private static int write(net.minecraft.server.level.ServerPlayer player,int count){
  var store=ServerFeatures.communityStore();var database=ServerDatabase.get();var server=player.server;String recipient=player.getStringUUID();ServerFeatures.storage(()->{try{database.transaction(()->{
   if(count==20)for(int n=0;n<25;n++){
    String name=String.format(java.util.Locale.ROOT,"FixturePlayer%02d",n);
    String id=java.util.UUID.nameUUIDFromBytes(name.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    store.seen(new dev.abros.rivet.core.CommunityStore.Actor(id,name,false,false));
    try(var query=database.connection().prepareStatement("INSERT INTO community_profile(player,about,interests) VALUES(?,?,?) ON CONFLICT(player) DO UPDATE SET about=excluded.about,interests=excluded.interests")){
     query.setString(1,id);query.setString(2,n%2==0?"PRIVATE_PROFILE_SECRET":"Public profile");query.setString(3,"fixture");query.executeUpdate();
    }
    store.record("profile-privacy",id,dev.abros.rivet.core.Json.parse(n%2==0?"{\"mode\":\"private\",\"statistics\":false}":"{\"mode\":\"public\",\"statistics\":true}"));
   }
   for(int i=0;i<count;i++)store.externalNotice(recipient,"Realtime "+System.nanoTime()+" "+"fixture text ".repeat(35));
   store.externalNotice(java.util.UUID.randomUUID().toString(),"OTHER_RECIPIENT_SECRET");
   if(count==5000)try(var query=database.connection().createStatement();var rows=query.executeQuery("SELECT count(*),count(*) FILTER (WHERE topic='notifications' AND entity='' AND recipient='') FROM community_events WHERE NOT delivered")){
    rows.next();if(rows.getLong(1)>=4224||rows.getLong(2)<1)throw new IllegalStateException("Producer outage checkpoint did not bound private invalidations before commit");
   }
   return null;});
   if(count==5000)System.out.println("RIVET_OUTBOX_PRODUCER_SERVER_OK pendingBounded=true fullReread=true privateIdentities=false");
   server.execute(()->player.sendSystemMessage(Component.literal("REALTIME_READY "+count)));
  }catch(Exception failure){System.out.println("RIVET_REALTIME_SERVER_FAILED");failure.printStackTrace();}});return 1;
 }
}
