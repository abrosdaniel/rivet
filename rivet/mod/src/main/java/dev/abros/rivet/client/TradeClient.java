package dev.abros.rivet.client;
import com.google.gson.*;
import dev.abros.rivet.network.TradeWire;
import dev.abros.rivet.server.TradeMenu;
import net.minecraft.client.Minecraft;
import net.neoforged.bus.api.IEventBus;
public final class TradeClient {
 private static JsonObject pending;
 private static java.util.List<TradeWire.Change> pendingChanges=java.util.List.of();
 private static long sequence,expected;
 private static net.minecraft.client.gui.screens.Screen source;
 private static net.minecraft.client.multiplayer.ClientPacketListener connection;
 private static boolean applying;
 public static void install(IEventBus bus){bus.addListener((net.neoforged.neoforge.client.event.RegisterMenuScreensEvent e)->e.register(TradeMenu.TYPE.get(),TradeScreen::new));TradeWire.receive=TradeClient::receive;
  net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(net.neoforged.bus.api.EventPriority.HIGHEST,TradeClient::opening);
  net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.ClientTickEvent.Post e)->{if(Minecraft.getInstance().player==null){pending=null;pendingChanges=java.util.List.of();source=null;connection=null;expected=0;sequence=0;return;}if(pending!=null&&Minecraft.getInstance().player!=null&&Minecraft.getInstance().player.containerMenu instanceof TradeMenu m&&m.containerId==pending.get("container").getAsInt()){apply(m,pending);pending=null;}});
 }
 private static void receive(TradeWire.State state){var j=JsonParser.parseString(state.json()).getAsJsonObject();String kind=j.get("kind").getAsString();if(kind.equals("tradeAdmin")||kind.equals("list")){long request=j.has("navigation")?j.get("navigation").getAsLong():0;if(!accepts(request))return;var mc=Minecraft.getInstance();applying=true;try{if(kind.equals("tradeAdmin")){if(mc.screen instanceof TradeAdminScreen admin&&admin.accepts(j))admin.append(j);else mc.setScreen(new TradeAdminScreen(j,state.changes()));}else{if(mc.screen instanceof TradeListScreen list&&list.accepts(j))list.append(j);else if(j.get("page").getAsInt()==0)mc.setScreen(new TradeListScreen(j));}source=mc.screen;}finally{applying=false;}return;}pendingChanges=state.changes();pending=j;}
 private static void apply(TradeMenu m,JsonObject j){m.frozen=j.has("frozen")&&j.get("frozen").getAsBoolean();m.dirty=j.get("dirty").getAsBoolean();m.otherDirty=j.get("otherDirty").getAsBoolean();m.changes.clear();for(var change:pendingChanges)m.changes.put(change.slot(),new TradeMenu.Change(change.before()==0?net.minecraft.world.item.ItemStack.EMPTY:change.item().copyWithCount(change.before()),change.after()==0?net.minecraft.world.item.ItemStack.EMPTY:change.item().copyWithCount(change.after())));m.revision=j.get("revision").getAsLong();m.status=j.get("status").getAsString();m.accepted=j.get("accepted").getAsBoolean();m.otherAccepted=j.get("otherAccepted").getAsBoolean();m.otherName=j.get("otherName").getAsString();m.otherId=j.get("otherId").getAsString();m.otherOnline=j.get("otherOnline").getAsBoolean();m.canCollect=j.get("canCollect").getAsBoolean();m.ownEmpty=j.get("ownEmpty").getAsBoolean();m.otherEmpty=j.get("otherEmpty").getAsBoolean();m.gift=j.get("gift").getAsBoolean();m.ownPage=j.get("ownPage").getAsInt();m.otherPage=j.get("otherPage").getAsInt();m.ownPages=j.get("ownPages").getAsInt();m.otherPages=j.get("otherPages").getAsInt();if(Minecraft.getInstance().screen instanceof TradeScreen s)s.update();}
 static boolean available(){var connection=Minecraft.getInstance().getConnection();return connection!=null&&connection.hasChannel(TradeWire.State.TYPE);}
 static void command(String command){
  var mc=Minecraft.getInstance();var current=mc.getConnection();if(current==null)return;
  if(current!=connection){connection=current;sequence=0;expected=0;pending=null;pendingChanges=java.util.List.of();}
  if(!current.hasChannel(TradeWire.Navigate.TYPE)){current.sendCommand(command);return;}
  source=mc.screen;expected=++sequence;
  net.neoforged.neoforge.network.PacketDistributor.sendToServer(new TradeWire.Navigate(expected,command));
 }
 private static boolean accepts(long request){
  if(request==0){expected=0;source=null;return true;}
  var mc=Minecraft.getInstance();
  return request==expected&&mc.getConnection()==connection&&mc.screen==source;
 }
 private static void cancel(){
  if(expected==0)return;
  expected=0;source=null;pending=null;pendingChanges=java.util.List.of();
  var current=Minecraft.getInstance().getConnection();
  if(current!=null&&current==connection&&current.hasChannel(TradeWire.Navigate.TYPE))
   net.neoforged.neoforge.network.PacketDistributor.sendToServer(new TradeWire.Navigate(++sequence,""));
 }
 private static void opening(net.neoforged.neoforge.client.event.ScreenEvent.Opening event){
  if(applying)return;
  if(event.getNewScreen() instanceof TradeScreen screen){
   var menu=screen.getMenu();
   if(accepts(menu.navigation)){source=screen;return;}
   // The server may have opened the native container just before cancellation arrived.
   // Close that container without closing the unrelated screen the player chose meanwhile.
   var mc=Minecraft.getInstance();
   if(mc.player!=null&&mc.player.containerMenu==menu){
    mc.getConnection().send(new net.minecraft.network.protocol.game.ServerboundContainerClosePacket(menu.containerId));
    mc.player.containerMenu=mc.player.inventoryMenu;
   }
   pending=null;pendingChanges=java.util.List.of();
   if(event.getCurrentScreen() instanceof TradeScreen)event.setNewScreen(null);else event.setCanceled(true);
   return;
  }
  if(event.getNewScreen()!=event.getCurrentScreen())cancel();
 }
}
