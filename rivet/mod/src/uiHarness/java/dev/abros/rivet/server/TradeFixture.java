package dev.abros.rivet.server;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.bus.api.SubscribeEvent;
import net.minecraft.commands.Commands;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.world.item.*;
@EventBusSubscriber(modid="rivet")
public final class TradeFixture {
 private static boolean cancelToss,cancelJoin;
 @SubscribeEvent public static void toss(net.neoforged.neoforge.event.entity.item.ItemTossEvent e){if("true".equals(System.getenv("RIVET_TRADE_FIXTURE"))&&cancelToss){e.getPlayer().getInventory().add(e.getEntity().getItem().copy());e.setCanceled(true);}}
 @SubscribeEvent public static void drop(net.neoforged.neoforge.event.entity.EntityJoinLevelEvent e){if("true".equals(System.getenv("RIVET_TRADE_FIXTURE"))&&!e.getLevel().isClientSide&&e.getEntity() instanceof net.minecraft.world.entity.item.ItemEntity item){if(cancelJoin)e.setCanceled(true);else item.setPickUpDelay(6000);}}

 @SubscribeEvent public static void commands(net.neoforged.neoforge.event.RegisterCommandsEvent e){if(!"true".equals(System.getenv("RIVET_TRADE_FIXTURE")))return;
  e.getDispatcher().register(Commands.literal("tradeFixture").then(Commands.argument("operation",StringArgumentType.word()).executes(c->{var p=c.getSource().getPlayerOrException();String op=StringArgumentType.getString(c,"operation");try{if(TradeTimingFixture.operation(p,op))return 1;}catch(Exception failure){throw new IllegalStateException(failure);}if(TradeCandidateFixture.operation(p,op))return 1;
   if(op.equals("seed")){p.getInventory().clearContent();p.getInventory().add(new ItemStack(p.getGameProfile().getName().equals("RivetTradeA")?Items.DIAMOND:Items.EMERALD,256));}
   else if(op.equals("adminDenied")){if(ServerCommands.allowed(p,"rivet.trade.view"))throw new IllegalStateException("Guest unexpectedly has staff access");try{var check=TradeAdministration.class.getDeclaredMethod("allowed",net.minecraft.server.level.ServerPlayer.class,String.class);check.setAccessible(true);for(String right:java.util.List.of("rivet.trade.view","rivet.trade.freeze","rivet.trade.cancel")){try{check.invoke(null,p,right);throw new IllegalStateException("Unauthorized trade access");}catch(java.lang.reflect.InvocationTargetException denied){if(!(denied.getCause() instanceof IllegalArgumentException))throw denied;}}System.out.println("RIVET_TRADE_ADMIN_DENIED_OK");}catch(ReflectiveOperationException failure){throw new IllegalStateException(failure);}}
   else if(op.equals("packed")){for(int i=0;i<36;i++)p.getInventory().setItem(i,new ItemStack(Items.STONE,64));}
   else if(op.equals("full")){for(int i=0;i<36;i++)p.getInventory().setItem(i,new ItemStack(Items.STONE,64));p.getInventory().setItem(8,ItemStack.EMPTY);}
   else if(op.equals("components")){p.getInventory().clearContent();var box=new ItemStack(Items.SHULKER_BOX);box.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME,net.minecraft.network.chat.Component.literal("Trade preservation"));box.set(net.minecraft.core.component.DataComponents.CONTAINER,net.minecraft.world.item.component.ItemContainerContents.fromItems(java.util.List.of(new ItemStack(Items.DIAMOND,37))));p.getInventory().setItem(0,box);}
   else if((op.equals("pages")||op.equals("pageControls"))){p.getInventory().clearContent();for(int i=0;i<19;i++){var item=new ItemStack(Items.DIAMOND);item.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME,net.minecraft.network.chat.Component.literal("Entry "+i));p.getInventory().setItem(i,item);}if(op.equals("pageControls")){p.getInventory().setItem(19,p.getInventory().getItem(0).copyWithCount(32));p.getInventory().setItem(20,p.getInventory().getItem(18).copyWithCount(2));p.getInventory().setItem(21,p.getInventory().getItem(0).copyWithCount(2));}}
   else if(op.equals("large")){for(int i=0;i<36;i++)p.getInventory().setItem(i,new ItemStack(Items.DIAMOND,64));}
   else if(op.equals("tossDeny")){cancelToss=true;}
   else if(op.equals("joinDeny")){cancelToss=false;cancelJoin=true;}
   else if(op.equals("dropAllow")){cancelToss=false;cancelJoin=false;}
   else if(op.equals("dropClear")){for(var item:p.serverLevel().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,p.getBoundingBox().inflate(64)))item.discard();}
   else if(op.equals("dropCheck")){
    int count=p.serverLevel().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,p.getBoundingBox().inflate(64)).stream().filter(item->item.getItem().is(Items.DIAMOND)).mapToInt(item->item.getItem().getCount()).sum();
    if(count!=129||p.getInventory().countItem(Items.DIAMOND)!=0||!(p.containerMenu instanceof TradeMenu menu)||!menu.getCarried().isEmpty()||menu.getSlot(0).getItem().getCount()!=127)throw new IllegalStateException("Server drop conservation failed: world="+count+" inventory="+p.getInventory().countItem(Items.DIAMOND));
    System.out.println("RIVET_TRADE_DROPS_WORLD_OK world=129 escrow=127 inventory=0");
   }
   else if(op.equals("space")){p.getInventory().setItem(8,ItemStack.EMPTY);}
   return 1;
  })));
 }
}
