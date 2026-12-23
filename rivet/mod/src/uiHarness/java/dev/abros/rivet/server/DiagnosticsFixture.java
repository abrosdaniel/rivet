package dev.abros.rivet.server;

import dev.abros.rivet.core.*;
import net.minecraft.commands.Commands;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.network.chat.Component;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.loading.FMLPaths;
import java.nio.file.*;
import java.util.concurrent.*;

/** Destructive pool failure is restricted to the final isolated diagnostics scenario. */
@EventBusSubscriber(modid="rivet")
public final class DiagnosticsFixture {
    private static final CountDownLatch release = new CountDownLatch(1);
    private static final String CANARY = "PRIVATE_DIAGNOSTICS_CANARY";
    private static boolean initialized;
    private static ServerPlayer closedWaiting;
    private static long closedDeadline;

    @SubscribeEvent public static void commands(net.neoforged.neoforge.event.RegisterCommandsEvent event) {
        if (!"true".equals(System.getenv("RIVET_DIAGNOSTICS_FIXTURE"))) return;
        event.getDispatcher().register(Commands.literal("diagnosticsFixture").requires(source->source.hasPermission(4))
                .then(Commands.literal("prepare").executes(c->prepare(c.getSource().getPlayerOrException())))
                .then(Commands.literal("healthyReport").executes(c->report(c.getSource().getPlayerOrException(),true)))
                .then(Commands.literal("closePool").executes(c->closePool(c.getSource().getPlayerOrException())))
                .then(Commands.literal("unavailableReport").executes(c->report(c.getSource().getPlayerOrException(),false))));
    }

    private static int prepare(ServerPlayer player) {
        if (initialized) throw new IllegalStateException("Diagnostics fixture may run only once");
        initialized=true;var workers=ServerDataRuntime.workers();var entered=new CountDownLatch(4);
        for(int n=0;n<4;n++)workers.execute(ServerWorkQueues.Lane.WRITE,()->{
            entered.countDown();try{release.await(60,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}
        });
        workers.execute(ServerWorkQueues.Lane.READ,()->{
            try {
                if(!entered.await(5,TimeUnit.SECONDS))throw new IllegalStateException("Write workers did not enter");
                // Logout and join writes can claim slots while we fill the queue.
                // All four workers are held, so a full queue must remain full.
                var lane=ServerWorkQueues.Lane.WRITE;
                for(int n=0;n<256 && workers.queued(lane)<256;n++){
                    try{workers.execute(lane,()->{});}
                    catch(RejectedExecutionException raced){
                        var state=workers.snapshot().get(lane);
                        if(state.stopping() || state.queued()!=256)throw raced;
                        break;
                    }
                }
                var full=workers.snapshot().get(lane);
                if(full.stopping() || full.capacity()!=256 || full.queued()!=256 || full.active()!=4)
                    throw new AssertionError("Expected saturated write lane: "+full);
                try{workers.execute(ServerWorkQueues.Lane.WRITE,()->{throw new AssertionError("Rejected work ran inline");});throw new AssertionError("Full queue accepted work");}
                catch(RejectedExecutionException expected){}
                var field=ServerFeatures.class.getDeclaredField("failures");field.setAccessible(true);
                ((FailureTracker)field.get(null)).record(CANARY,new IllegalStateException(CANARY),System.currentTimeMillis());
                player.server.execute(()->message(player,"DIAGNOSTICS_QUEUE_READY"));
            }catch(Throwable failure){fail(player,failure);}
        });return 1;
    }

    private static int report(ServerPlayer player,boolean healthy) {
        ServerFeatures.read(()->{
            try {
                var directory=FMLPaths.GAMEDIR.get().resolve("rivet/diagnostics");
                java.util.List<Path> files;
                try(var stream=Files.list(directory)){files=stream.filter(path->path.getFileName().toString().startsWith("report-")).toList();}
                if(files.size()!=(healthy?1:2))throw new IllegalStateException("Wrong report count");
                var newest=new com.google.gson.JsonObject();long at=-1;
                for(var file:files){String text=Files.readString(file);if(text.contains(CANARY)||text.contains(player.getStringUUID())||text.contains(player.getGameProfile().getName()))throw new IllegalStateException("Private data in report");var value=Json.parse(text);long created=value.get("createdAt").getAsLong();if(created>at){at=created;newest=value;}}
                if(newest.get("databaseHealthy").getAsBoolean()!=healthy)throw new IllegalStateException("Report database state incorrect");
                if(!newest.has("queues")||!newest.has("databasePool"))throw new IllegalStateException("Report operational state missing");
                var trade=newest.getAsJsonObject("trade");String tradeState=Json.opt(trade,"state","");
                if(healthy?!java.util.Set.of("READY","BUSY").contains(tradeState):!tradeState.equals("FAILED"))throw new IllegalStateException("Trade health missing or misleading");
                if(!trade.has("diskCheckedAt")||trade.get("diskCheckedAt").getAsLong()<=0||trade.getAsJsonObject("queue").get("capacity").getAsInt()!=64)throw new IllegalStateException("Trade IO diagnostics missing");
                if(healthy){var write=newest.getAsJsonObject("queues").getAsJsonObject("WRITE");if(write.get("queued").getAsInt()!=256||write.get("oldestAgeMillis").getAsLong()==0||write.get("rejected").getAsLong()==0)throw new IllegalStateException("Saturated queue diagnostics missing");}
                if(!healthy){var delivery=newest.getAsJsonObject("outbox").getAsJsonObject("delivery");
                    if(delivery.get("failed").getAsLong()<3||delivery.get("firstFailureAt").getAsLong()<=0||delivery.get("lastFailureAt").getAsLong()<=delivery.get("firstFailureAt").getAsLong())throw new IllegalStateException("Retry diagnostics missing while database is closed");}
                player.server.execute(()->message(player,healthy?"DIAGNOSTICS_HEALTHY_REPORT_OK":"DIAGNOSTICS_UNAVAILABLE_REPORT_OK"));
            }catch(Throwable failure){fail(player,failure);}
        });return 1;
    }

    private static int closePool(ServerPlayer player) {
        try {
            var runtime=ServerTrades.require(player).runtime();
            var failure=runtime.getClass().getDeclaredMethod("fail",Throwable.class);failure.setAccessible(true);
            failure.invoke(runtime,new java.io.IOException(CANARY));
            if(!Json.opt(ServerTrades.diagnostics(player.server),"state","").equals("FAILED"))throw new IllegalStateException("Trade failure did not suspend runtime");
        }catch(Exception failure){fail(player,failure);return 0;}
        release.countDown();var database=ServerDatabase.get();var workers=ServerDataRuntime.workers();
        workers.execute(ServerWorkQueues.Lane.READ,()->{
            try {
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                while(workers.queued(ServerWorkQueues.Lane.WRITE)>0&&System.nanoTime()<deadline)Thread.sleep(10);
                if(workers.queued(ServerWorkQueues.Lane.WRITE)!=0)throw new IllegalStateException("Write queue did not drain");
                database.close();player.server.execute(()->{closedWaiting=player;closedDeadline=System.currentTimeMillis()+20000;});
            }catch(Throwable failure){fail(player,failure);}
        });return 1;
    }
    @SubscribeEvent public static void tick(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event){
        if(closedWaiting==null)return;
        if(ServerChangeDelivery.diagnostics().get("failed").getAsLong()>=3){
            var player=closedWaiting;closedWaiting=null;message(player,"DIAGNOSTICS_POOL_CLOSED");
        }else if(System.currentTimeMillis()>closedDeadline){var player=closedWaiting;closedWaiting=null;fail(player,new IllegalStateException("Outbox did not retry after pool closure"));}
    }
    private static void message(ServerPlayer player,String value){player.sendSystemMessage(Component.literal(value));}
    private static void fail(ServerPlayer player,Throwable failure){release.countDown();System.out.println("RIVET_DIAGNOSTICS_SERVER_FAILED");failure.printStackTrace();player.server.execute(()->message(player,"DIAGNOSTICS_FIXTURE_ERROR"));}
}
