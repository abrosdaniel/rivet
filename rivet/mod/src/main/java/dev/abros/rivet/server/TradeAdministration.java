package dev.abros.rivet.server;
import com.mojang.brigadier.arguments.*;
import net.minecraft.commands.Commands;
import net.minecraft.server.level.ServerPlayer;
/** Read-only inspection is separate from participant containers; every request rechecks rights. */
final class TradeAdministration {
 static void register(net.neoforged.neoforge.event.RegisterCommandsEvent e){
  var root=Commands.literal("tradeadmin").requires(s->ServerCommands.allowed(s,"rivet.trade.view"))
   .executes(c->{list(c.getSource().getPlayerOrException(),0);return 1;})
   .then(Commands.literal("list").then(Commands.argument("page",IntegerArgumentType.integer(0,100000)).executes(c->{list(c.getSource().getPlayerOrException(),IntegerArgumentType.getInteger(c,"page"));return 1;})))
   .then(Commands.literal("inspect").then(Commands.argument("id",StringArgumentType.word()).then(Commands.argument("event",IntegerArgumentType.integer(-2)).then(Commands.argument("page",IntegerArgumentType.integer(0,100000)).executes(c->{detail(c.getSource().getPlayerOrException(),StringArgumentType.getString(c,"id"),IntegerArgumentType.getInteger(c,"event"),IntegerArgumentType.getInteger(c,"page"));return 1;})))))
   .then(Commands.literal("change").then(Commands.argument("id",StringArgumentType.word()).then(Commands.argument("revision",LongArgumentType.longArg(1)).then(Commands.argument("operation",StringArgumentType.word()).then(Commands.argument("reason",StringArgumentType.greedyString()).executes(c->{change(c.getSource().getPlayerOrException(),StringArgumentType.getString(c,"id"),LongArgumentType.getLong(c,"revision"),StringArgumentType.getString(c,"operation"),StringArgumentType.getString(c,"reason"));return 1;}))))));
  e.getDispatcher().register(Commands.literal("rivet").then(root));
 }
 private static ServerTrades allowed(ServerPlayer p,String right){var s=ServerTrades.require(p);if(!ServerCommands.allowed(p,"rivet.trade.view")||!ServerCommands.allowed(p,right))throw new IllegalArgumentException("trade.denied");return s;}
 static void list(ServerPlayer player,int page){try{allowed(player,"rivet.trade.view").runtime().adminList(player,page);}catch(Exception failure){ServerTrades.error(player,failure);}}
 static void detail(ServerPlayer player,String id,int event,int page){try{allowed(player,"rivet.trade.view").runtime().adminDetail(player,id,event,page);}catch(Exception failure){ServerTrades.error(player,failure);}}
 static void change(ServerPlayer player,String id,long revision,String operation,String reason){try{
  String right=switch(operation){case "freeze","unfreeze"->"rivet.trade.freeze";case "cancel"->"rivet.trade.cancel";default->throw new IllegalArgumentException("trade.action");};
  allowed(player,right).runtime().adminChange(player,id,revision,operation,reason);
 }catch(Exception failure){ServerTrades.error(player,failure);}}
 private TradeAdministration(){}
}
