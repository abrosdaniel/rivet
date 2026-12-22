package dev.abros.rivet.server;

import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Actual audit writer and maintenance owner; no alternate history read implementation. */
@EventBusSubscriber(modid="rivet")
public final class AuditHistoryFixture {
    private static boolean seeded;
    @SubscribeEvent public static void commands(net.neoforged.neoforge.event.RegisterCommandsEvent event){
        if(!"true".equals(System.getenv("RIVET_AUDIT_HISTORY_FIXTURE")))return;
        var root=Commands.literal("auditHistoryFixture").requires(source->source.hasPermission(4));
        for(String operation:java.util.List.of("seed","lower","cleanup","finish"))root.then(Commands.literal(operation).executes(context->{
            var player=context.getSource().getPlayerOrException();var server=player.server;
            if(!player.getGameProfile().getName().equals("RivetAuditTest"))throw new IllegalStateException("Wrong audit fixture identity");
            ServerFeatures.storage(()->{try{
                var store=ServerFeatures.communityStore();
                if(operation.equals("seed")){
                    if(seeded||!store.records("audit").isEmpty())throw new IllegalStateException("Audit fixture requires fresh journal");
                    store.retention(30,30,2000);
                    store.transaction(()->{for(int i=0;i<1100;i++)store.audit("AuditFixture","Audit row "+i,"detail "+i);});
                    if(store.records("audit").size()!=1100)throw new IllegalStateException("Seeded journal size differs");
                    seeded=true;
                }else if(operation.equals("lower")){
                    store.retention(30,30,100);
                    if(store.records("audit").size()!=1100||store.retentionPreview(System.currentTimeMillis()).get("audit").getAsInt()!=1000)throw new IllegalStateException("Limit was not lowered before cleanup");
                    System.out.println("RIVET_AUDIT_LOWERED physical=1100 visible=100");
                }else if(operation.equals("cleanup")){
                    long now=System.currentTimeMillis();for(int i=1;i<=4;i++)store.reminders(now+i*30001L);
                    if(store.records("audit").size()!=100)throw new IllegalStateException("Maintenance did not converge to current limit");
                    System.out.println("RIVET_AUDIT_CLEANUP_OK retained=100");
                }else if(operation.equals("finish")){
                    if(store.records("audit").size()!=100)throw new IllegalStateException("Reconnect changed persisted journal");
                    System.out.println("RIVET_AUDIT_SERVER_OK retained=100");
                }
                server.execute(()->player.sendSystemMessage(Component.literal("RIVET_AUDIT_"+operation.toUpperCase(java.util.Locale.ROOT))));
            }catch(Exception failure){System.out.println("RIVET_AUDIT_SERVER_FAILED");failure.printStackTrace();}});
            return 1;
        }));event.getDispatcher().register(root);
    }
    private AuditHistoryFixture(){}
}
