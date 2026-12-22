package dev.abros.rivet.server;

import dev.abros.rivet.core.CommunityReports;
import dev.abros.rivet.core.Json;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.commands.Commands;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Fresh isolated data only: retention must never own escrow or a support reply. */
@EventBusSubscriber(modid = "rivet")
public final class NotificationRetentionFixture {
    private static final UUID SENDER = UUID.nameUUIDFromBytes("OfflinePlayer:RetentionSender".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    private static UUID owner;
    private static String trade, report, group;
    private static boolean seeded, evicting, evicted;

    @SubscribeEvent public static void commands(net.neoforged.neoforge.event.RegisterCommandsEvent event) {
        if (!"true".equals(System.getenv("RIVET_NOTIFICATION_RETENTION_FIXTURE"))) return;
        event.getDispatcher().register(Commands.literal("noticeRetentionFixture").requires(source -> source.hasPermission(4))
            .then(Commands.literal("seed").executes(context -> seed(context.getSource().getPlayerOrException())))
            .then(Commands.literal("evict").executes(context -> evict(context.getSource().getPlayerOrException())))
            .then(Commands.literal("groupSeed").executes(context -> groupNotice(context.getSource().getPlayerOrException(), false)))
            .then(Commands.literal("groupDelete").executes(context -> groupNotice(context.getSource().getPlayerOrException(), true)))
            .then(Commands.literal("verify").executes(context -> verify(context.getSource().getPlayerOrException()))));
    }

    private static int seed(ServerPlayer player) {
        if (owner != null) throw new IllegalStateException("Retention fixture must use a fresh profile");
        owner = player.getUUID();
        if (!player.getInventory().isEmpty()) throw new IllegalStateException("Retention fixture requires an empty isolated inventory");
        var box = new ItemStack(Items.SHULKER_BOX);
        box.set(DataComponents.CUSTOM_NAME, Component.literal("Retention escrow"));
        box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(new ItemStack(Items.DIAMOND, 37))));
        var items = List.of(TradeItems.encode(new ItemStack(Items.EMERALD, 29), player.registryAccess()), TradeItems.encode(box, player.registryAccess()));
        String who = player.getStringUUID(), name = player.getGameProfile().getName();
        long now = System.currentTimeMillis();
        var service = ServerTrades.require(player);
        {
            complete(player, TradeCandidateFixture.storage(service).query(repository -> {
                String id = repository.create(SENDER.toString(), "RetentionSender", who, name, now, 86400000, 100, ignored -> "");
                TradeCandidateFixture.change(repository, id, mutation -> {
                    mutation.edit(SENDER.toString(), mutation.deal().revision, items, 100);
                    mutation.action(SENDER.toString(), mutation.deal().revision, "send", now);
                    mutation.action(who, mutation.deal().revision, "accept", now);
                });
                return id;
            }), id -> { trade = id; seedReport(player, who, name, now); });
        }
        return 1;
    }

    private static void seedReport(ServerPlayer player, String who, String name, long now) {
        var server = player.server;
        ServerFeatures.storage(() -> {
            try {
                var reports = new CommunityReports(ServerFeatures.communityStore());
                String id = reports.submit(UUID.fromString(who), name, Json.parse("{\"message\":\"Retention request\"}"), now);
                reports.reply(id, "Fixture staff", "Retention reply remains available", false);
                server.execute(() -> { report = id; seeded = true; signal(player, "SEEDED"); });
            } catch (Exception failure) { failed(failure); }
        });
    }

    private static int evict(ServerPlayer player) {
        owned(player);
        if (evicted) { signal(player, "EVICTED"); return 1; }
        if (!seeded || evicting) return 1;
        evicting = true;
        var service = ServerTrades.require(player);
        {
            complete(player, TradeCandidateFixture.storage(service).query(repository -> repository.pendingNotices(32).isEmpty()), settled -> {
                if (settled) flood(player); else evicting = false;
            });
        }
        return 1;
    }

    private static void flood(ServerPlayer player) {
        String who = player.getStringUUID(); var server = player.server;
        ServerFeatures.storage(() -> {
            try {
                var database = ServerDatabase.get(); var store = ServerFeatures.communityStore();
                boolean done = database.transaction(() -> {
                    // Both original notices must have actually reached persistence first.
                    if (targetCount(who) != 2) return false;
                    for (int i = 0; i < 201; i++) store.externalNotice(who, "Retention filler " + i);
                    if (targetCount(who) != 0 || count(who) != 200) throw new IllegalStateException("Retention did not remove exactly the old cards");
                    if (!Json.str(new CommunityReports(store).get(owner, report), "reply").equals("Retention reply remains available"))
                        throw new IllegalStateException("Report data was removed by notice retention");
                    return true;
                });
                server.execute(() -> { evicting = false; if (done) { evicted = true; signal(player, "EVICTED"); } });
            } catch (Exception failure) { failed(failure); }
        });
    }

    private static int verify(ServerPlayer player) {
        owned(player);
        if (!evicted) throw new IllegalStateException("Retention has not completed");
        int emeralds = 0, boxes = 0;
        for (var stack : player.getInventory().items) {
            if (stack.is(Items.EMERALD)) emeralds += stack.getCount();
            else if (stack.is(Items.SHULKER_BOX)) {
                boxes += stack.getCount();
                if (!stack.getHoverName().getString().equals("Retention escrow") || stack.getOrDefault(DataComponents.CONTAINER, ItemContainerContents.EMPTY).stream()
                        .filter(item -> item.is(Items.DIAMOND)).mapToInt(ItemStack::getCount).sum() != 37)
                    throw new IllegalStateException("Claim changed nested item components");
            } else if (!stack.isEmpty()) throw new IllegalStateException("Unexpected fixture inventory item");
        }
        if (emeralds != 29 || boxes != 1) throw new IllegalStateException("Claim lost or duplicated items");
        var service = ServerTrades.require(player); String who = player.getStringUUID();
        {
            complete(player, TradeCandidateFixture.storage(service).query(repository -> repository.deal(trade).items(who).isEmpty()), empty -> verified(player, empty));
        }
        return 1;
    }

    private static void verified(ServerPlayer player, boolean empty) {
        if (!empty) throw new IllegalStateException("Collected escrow still owns items");
        System.out.println("RIVET_RETENTION_SERVER_OK retained=200 escrow=true components=true");
        signal(player, "VERIFIED");
    }
    private static int groupNotice(ServerPlayer player, boolean delete) {
        owned(player);String who=player.getStringUUID(),name=player.getGameProfile().getName();var server=player.server;
        ServerFeatures.storage(()->{try {
            var store=ServerFeatures.communityStore();
            store.transaction(()->{
                var author=new dev.abros.rivet.core.CommunityStore.Actor(SENDER.toString(),"RetentionSender",true,false);
                if(!delete) {
                    if(group!=null)throw new IllegalStateException("Group notice already seeded");
                    var read=Json.parse("{\"section\":\"notifications\",\"op\":\"read\",\"id\":\"\"}");
                    store.request(new dev.abros.rivet.core.CommunityStore.Actor(who,name,false,false),read);
                    store.seen(author);var create=Json.parse("{\"section\":\"groups\",\"op\":\"create\",\"title\":\"Group notice removal\",\"description\":\"Unread removal fixture\"}");
                    create.add("type",store.configuration().getAsJsonArray("groupTypes").get(0));group=Json.str(store.request(author,create).getAsJsonObject("detail"),"id");
                    var invite=Json.parse("{\"section\":\"groups\",\"op\":\"invite\"}");invite.addProperty("id",group);invite.addProperty("target",who);store.request(author,invite);
                    if(store.unread(who)!=1)throw new IllegalStateException("Group fixture expected one unread invitation");
                } else {
                    if(group==null)throw new IllegalStateException("Group notice not seeded");
                    var request=Json.parse("{\"section\":\"groups\",\"op\":\"delete\"}");request.addProperty("id",group);store.request(author,request);
                    if(store.unread(who)!=0)throw new IllegalStateException("Group delete retained its live notice");
                }
            });
            server.execute(()->{if(delete)System.out.println("RIVET_RETENTION_GROUP_NOTICE_OK unread=0");signal(player,delete?"GROUP_DELETED":"GROUP_SEEDED");});
        }catch(Exception failure){failed(failure);}});return 1;
    }
    private static long targetCount(String who) throws Exception {
        try (var query = ServerDatabase.get().connection().prepareStatement("SELECT count(*) FROM notices WHERE recipient=? AND body->>'target' IN (?,?)")) {
            query.setString(1, who); query.setString(2, trade); query.setString(3, report);
            try (var rows = query.executeQuery()) { rows.next(); return rows.getLong(1); }
        }
    }
    private static long count(String who) throws Exception {
        try (var query = ServerDatabase.get().connection().prepareStatement("SELECT count(*) FROM notices WHERE recipient=?")) {
            query.setString(1, who); try (var rows = query.executeQuery()) { rows.next(); return rows.getLong(1); }
        }
    }
    private static void owned(ServerPlayer player) { if (!player.getUUID().equals(owner)) throw new IllegalStateException("Wrong retention fixture identity"); }
    private static void signal(ServerPlayer player, String step) { player.sendSystemMessage(Component.literal("RIVET_RETENTION_" + step)); }
    private static <T> void complete(ServerPlayer player, CompletableFuture<T> future, java.util.function.Consumer<T> done) {
        future.whenComplete((value, error) -> player.server.execute(() -> { if (error != null) failed(error); else done.accept(value); }));
    }
    private static void failed(Throwable failure) { System.out.println("RIVET_RETENTION_SERVER_FAILED"); failure.printStackTrace(); }
    private NotificationRetentionFixture() {}
}
