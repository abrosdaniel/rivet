package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.PagedMenuController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Actual menu entries and native collection after important cards fall out of retention. */
@EventBusSubscriber(modid = "rivet", value = Dist.CLIENT)
public final class NotificationRetentionHarness {
    private static String address;
    private static int phase = -1, checks;
    private static long deadline, next;
    private static boolean seeded, evicted, verified, groupSeeded, groupDeleted, done;
    @SubscribeEvent public static void chat(net.neoforged.neoforge.client.event.ClientChatReceivedEvent event) {
        if (address == null) return;
        switch (event.getMessage().getString()) {
            case "RIVET_RETENTION_SEEDED" -> seeded = true;
            case "RIVET_RETENTION_EVICTED" -> evicted = true;
            case "RIVET_RETENTION_VERIFIED" -> verified = true;
            case "RIVET_RETENTION_GROUP_SEEDED" -> groupSeeded = true;
            case "RIVET_RETENTION_GROUP_DELETED" -> groupDeleted = true;
        }
    }
    @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event) {
        address = System.getenv("RIVET_NOTIFICATION_RETENTION_ADDRESS");
        if (address == null || done) return;
        var mc = Minecraft.getInstance(); long now = System.currentTimeMillis();
        try {
            if (phase == -1) {
                if (!(mc.screen instanceof TitleScreen)) return;
                deadline = now + 150000;
                mc.options.guiScale().set(2); mc.resizeDisplay(); connect(); phase = 0; return;
            }
            if (now > deadline) throw new IllegalStateException("Retention consumer timeout at phase " + phase + " screen=" + (mc.screen==null?"none":mc.screen.getClass().getSimpleName()));
            if (phase == 10) { if (now < next) return; connect(); phase = 11; return; }
            if (mc.player == null || !ServerMenuClient.available() || !TradeClient.available()) return;
            if (phase == 0) {
                if (mc.screen != null) {
                    System.out.println("RIVET_RETENTION_WAITING_FOR_WORLD screen=" + mc.screen.getClass().getSimpleName());
                    return;
                }
                command("seed"); phase = 1; return;
            }
            if (phase == 1) {
                if (!seeded || unread() < 2) return;
                check(mc.screen == null, "Initial notice push opened a screen: " + (mc.screen == null ? "none" : mc.screen.getClass().getSimpleName()));
                command("evict"); next = now + 750; phase = 2; return;
            }
            if (phase == 2) {
                if (!evicted) { if (now >= next) { command("evict"); next = now + 750; } return; }
                if (unread() != 200) return;
                check(mc.screen == null, "Retention push opened a screen");
                // Enter through the same sidebar and closed-offers tab as the player.
                mc.setScreen(new ServerMenuScreen(null, "help")); press(CommunityScreen.name("trades")); phase = 3; return;
            }
            if (phase == 3) {
                if (!(mc.screen instanceof TradeListScreen)) return;
                press(Client.text("trade.tab.2")); phase = 4; return;
            }
            if (phase == 4) {
                if (!(mc.screen instanceof TradeListScreen)) return;
                var card = mc.screen.children().stream().filter(child -> child instanceof TradeCard)
                    .map(child -> (TradeCard) child).filter(child -> child.getMessage().getString().contains("RetentionSender")).findFirst();
                if (card.isEmpty()) return;
                UiGeometryHarness.verify(mc.screen); card.get().onPress(); phase = 5; return;
            }
            if (phase == 5) {
                if (!(mc.screen instanceof TradeScreen screen) || !screen.getMenu().status.equals("completed")) return;
                check(!screen.getMenu().ownEmpty && screen.getMenu().canCollect, "Retained completed offer lost collection rights");
                press(Client.text("trade.collect.all")); phase = 6; return;
            }
            if (phase == 6) {
                if (!(mc.screen instanceof TradeScreen screen) || !screen.getMenu().fullyCollected()) return;
                inventory(); press(Client.text("trade.done"));
                mc.setScreen(new ServerMenuScreen(null, "help")); press(Client.text("server.myReports")); phase = 7; return;
            }
            if (phase == 7) {
                if (!(mc.screen instanceof FeatureListScreen screen)) return;
                var controller = (PagedMenuController) field(screen, "controller");
                if (controller.busy()) return;
                check(!controller.failed(), "Reports failed after notice eviction");
                var card = screen.children().stream().filter(child -> child instanceof CommunityCard)
                    .map(child -> (CommunityCard) child).filter(child -> child.getMessage().getString().contains("Retention request")).findFirst();
                check(card.isPresent(), "Support record disappeared with its notice");
                card.orElseThrow().onPress(); next = now + 350; phase = 8; return;
            }
            if (phase == 8) {
                if (!(mc.screen instanceof ReportDetailScreen screen) || now < next) return;
                var report = (JsonObject) field(screen, "report");
                check(Json.str(report, "reply").equals("Retention reply remains available"), "Persisted reply did not reach actual detail screen");
                var pane = (ContentPane) field(screen, "pane");
                check(((String) field(pane, "text")).contains("Retention reply remains available"), "Report detail omitted the reply from its rendered text");
                UiGeometryHarness.verify(screen); screen.onClose(); mc.setScreen(null);
                command("verify"); phase = 9; return;
            }
            if (phase == 9) {
                if (!verified) return;
                mc.level.disconnect(); mc.disconnect(); next = now + 1000; phase = 10; return;
            }
            if (phase == 11) {
                if(mc.screen!=null){System.out.println("RIVET_RETENTION_RECONNECT_WAIT screen="+mc.screen.getClass().getSimpleName());return;}
                inventory(); verified = false; command("verify");
                TradeClient.command("rivet trades 2 0"); phase = 12; return;
            }
            if (phase == 12) {
                if (!(mc.screen instanceof TradeListScreen) || !verified) return;
                var cards = mc.screen.children().stream().filter(child -> child instanceof TradeCard).map(child -> (TradeCard) child).toList();
                check(cards.size() == 1, "Reconnect lost or duplicated the completed exchange");
                cards.getFirst().onPress(); phase = 13; return;
            }
            if (phase == 13) {
                if (!(mc.screen instanceof TradeScreen screen) || !screen.getMenu().status.equals("completed")) return;
                check(screen.getMenu().fullyCollected(), "Reconnect resurrected already collected escrow");
                inventory();press(Client.text("trade.done"));mc.setScreen(null);command("groupSeed");phase=14;return;
            }
            if (phase == 14) {
                if(!groupSeeded||unread()!=1)return;
                check(mc.screen==null,"Group notice opened an unsolicited screen");mc.setScreen(new NotificationPopup(null));phase=15;return;
            }
            if (phase == 15) {
                if(!(mc.screen instanceof NotificationPopup popup))return;var controller=(PagedMenuController)field(popup,"controller");if(controller.busy())return;
                check(!controller.failed(),"Group invitation inbox failed");
                check(controller.entries().asList().stream().anyMatch(row->Json.str(row.getAsJsonObject(),"title").contains("Group notice removal")),"Actual inbox omitted group invitation");
                command("groupDelete");phase=16;return;
            }
            if (phase == 16) {
                if(!groupDeleted||unread()!=0||!(mc.screen instanceof NotificationPopup popup))return;
                var controller=(PagedMenuController)field(popup,"controller");if(controller.busy())return;
                if(controller.entries().asList().stream().anyMatch(row->Json.str(row.getAsJsonObject(),"title").contains("Group notice removal")))return;
                check(!controller.failed(),"Group delete failed to refresh actual inbox");check(unread()==0,"Group delete left a stale unread counter");
                System.out.println("RIVET_RETENTION_OK checks=" + checks + " retained=200 tradeMenu=true reportDetail=true components=true reconnect=true groupDelete=true");
                done = true; mc.stop();
            }
        } catch (Throwable failure) {
            done = true; System.out.println("RIVET_RETENTION_FAILED phase=" + phase); failure.printStackTrace(); mc.stop();
        }
    }
    private static void inventory() {
        int emeralds = 0, boxes = 0;
        for (var stack : Minecraft.getInstance().player.getInventory().items) {
            if (stack.is(Items.EMERALD)) emeralds += stack.getCount();
            else if (stack.is(Items.SHULKER_BOX)) {
                boxes += stack.getCount();
                check(stack.getHoverName().getString().equals("Retention escrow"), "Claim lost the container name");
                check(stack.getOrDefault(DataComponents.CONTAINER, ItemContainerContents.EMPTY).stream()
                    .filter(item -> item.is(Items.DIAMOND)).mapToInt(ItemStack::getCount).sum() == 37, "Claim lost nested items");
            } else check(stack.isEmpty(), "Unexpected item after claim");
        }
        check(emeralds == 29 && boxes == 1, "Claim lost or duplicated inventory items");
    }
    private static int unread() { return ServerMenuClient.state.has("unread") ? ServerMenuClient.state.get("unread").getAsInt() : 0; }
    private static void command(String operation) { Minecraft.getInstance().player.connection.sendCommand("noticeRetentionFixture " + operation); }
    private static void connect() { ConnectScreen.startConnecting(new TitleScreen(), Minecraft.getInstance(), ServerAddress.parseString(address), new ServerData("Retention test", address, ServerData.Type.OTHER), false, null); }
    private static void press(String label) {
        var button = Minecraft.getInstance().screen.children().stream().filter(child -> child instanceof Button)
            .map(child -> (Button) child).filter(child -> child.visible && child.active && child.getMessage().getString().equals(label)).findFirst();
        check(button.isPresent(), "Missing active consumer action: " + label); button.orElseThrow().onPress();
    }
    private static Object field(Object target, String name) throws ReflectiveOperationException { var field = target.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(target); }
    private static void check(boolean ok, String message) { checks++; if (!ok) throw new IllegalStateException(message); }
    private NotificationRetentionHarness() {}
}
