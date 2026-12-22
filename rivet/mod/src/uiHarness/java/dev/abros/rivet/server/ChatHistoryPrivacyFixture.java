package dev.abros.rivet.server;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.ChatEffectEnvelope;
import dev.abros.rivet.core.ChatHistory;
import dev.abros.rivet.core.CommunityStore;
import dev.abros.rivet.core.Json;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Isolated fixture: domain membership changes, persistent history and the production replay lane. */
@EventBusSubscriber(modid = "rivet")
public final class ChatHistoryPrivacyFixture {
    private static final CommunityStore.Actor OWNER = actor("HistoryOwner");
    private static final CommunityStore.Actor MEMBER = actor("RivetHistoryIn");
    private static final CommunityStore.Actor OUTSIDE = actor("RivetHistoryOut");
    private static volatile String group;

    @SubscribeEvent public static void commands(net.neoforged.neoforge.event.RegisterCommandsEvent event) {
        if (!"true".equals(System.getenv("RIVET_CHAT_PRIVACY_FIXTURE"))) return;
        event.getDispatcher().register(Commands.literal("chatPrivacyFixture").requires(source -> source.hasPermission(4))
            .then(Commands.literal("seed").executes(context -> {
                var registry = context.getSource().getServer().registryAccess();
                var bodies = new java.util.LinkedHashMap<String, String>();
                for (String name : List.of("GLOBAL", "MEMBER", "OUTSIDE", "GROUP")) {
                    var component = Component.literal("RIVET_Q24_HISTORY_" + name)
                        .withStyle(style -> style.withInsertion(new ChatEffectEnvelope(4, 12345L).encode()));
                    bodies.put(name, Component.Serializer.toJson(component, registry));
                }
                ServerFeatures.storage(() -> {
                    try {
                        if (group != null) throw new IllegalStateException("Use a fresh privacy fixture");
                        var store = ServerFeatures.communityStore();
                        for (var actor : List.of(OWNER, MEMBER, OUTSIDE)) store.seen(actor);
                        var create = input("create"); create.addProperty("title", "HistoryPrivacy");
                        create.addProperty("description", "Isolated history audience");
                        create.add("type", store.configuration().getAsJsonArray("groupTypes").get(0));
                        group = Json.str(store.request(OWNER, create).getAsJsonObject("detail"), "id");
                        var history = new ChatHistory(ServerDatabase.get(), 100, 7); long now = System.currentTimeMillis();
                        history.append("global", now, bodies.get("GLOBAL"), List.of());
                        history.append("local", now, bodies.get("MEMBER"), List.of(MEMBER.id()));
                        history.append("local", now, bodies.get("OUTSIDE"), List.of(OUTSIDE.id()));
                        history.append(group, now, bodies.get("GROUP"), List.of());
                        // Current membership deliberately grants group messages from before joining.
                        var invite = input("invite"); invite.addProperty("target", MEMBER.id()); store.request(OWNER, invite);
                        var accept = input("invitation"); accept.addProperty("accept", true); store.request(MEMBER, accept);
                        System.out.println("RIVET_CHAT_PRIVACY_SEEDED messages=4");
                    } catch (Exception failure) { failed(failure); }
                }); return 1;
            }))
            .then(Commands.literal("revoke").executes(context -> {
                ServerFeatures.storage(() -> {
                    try {
                        if (group == null) throw new IllegalStateException("Privacy fixture not seeded");
                        var remove = input("plusRemoveMember"); remove.addProperty("target", MEMBER.id());
                        remove.addProperty("reason", "Privacy regression");
                        ServerFeatures.communityStore().request(OWNER, remove);
                        System.out.println("RIVET_CHAT_PRIVACY_REVOKED");
                    } catch (Exception failure) { failed(failure); }
                }); return 1;
            }))
            .then(Commands.literal("replay").executes(context -> {
                var player = context.getSource().getPlayerOrException();
                if (!player.getUUID().toString().equals(MEMBER.id()) && !player.getUUID().toString().equals(OUTSIDE.id()))
                    throw new IllegalStateException("Unexpected privacy fixture identity");
                ServerChatHistory.joined(player); return 1;
            })));
    }
    private static JsonObject input(String operation) { var value = new JsonObject(); value.addProperty("section", "groups"); value.addProperty("op", operation); if (group != null) value.addProperty("id", group); return value; }
    private static CommunityStore.Actor actor(String name) { return new CommunityStore.Actor(UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8)).toString(), name, false, false); }
    private static void failed(Exception failure) { System.out.println("RIVET_CHAT_PRIVACY_SERVER_FAILED"); failure.printStackTrace(); }
    private ChatHistoryPrivacyFixture() {}
}
