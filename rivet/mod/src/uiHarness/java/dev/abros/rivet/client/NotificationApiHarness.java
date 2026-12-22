package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.HudNoticeQueue;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.PagedMenuController;
import java.util.List;
import java.util.TimeZone;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.resources.language.ClientLanguage;
import net.minecraft.locale.Language;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** External HTTP publication consumed by the real HUD, inbox, read action and reconnect. */
@EventBusSubscriber(modid = "rivet", value = Dist.CLIENT)
public final class NotificationApiHarness {
    private static String address, noticeId;
    private static int phase = -1, checks;
    private static long deadline, next, createdAt, expiresAt;
    private static boolean seeded, updated, revoked, expirySeeded, expiryVerified, done;
    private static TimeZone originalZone;
    @SubscribeEvent public static void chat(net.neoforged.neoforge.client.event.ClientChatReceivedEvent event) {
        if (address == null) return;
        switch (event.getMessage().getString()) {
            case "RIVET_NOTIFICATION_API_SEED" -> seeded = true;
            case "RIVET_NOTIFICATION_API_UPDATE" -> updated = true;
            case "RIVET_NOTIFICATION_API_REVOKE" -> revoked = true;
            case "RIVET_NOTIFICATION_API_EXPIRY" -> expirySeeded = true;
            case "RIVET_NOTIFICATION_API_EXPIRED" -> expiryVerified = true;
        }
    }
    @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event) {
        address = System.getenv("RIVET_NOTIFICATION_API_ADDRESS");
        if (address == null || done) return;
        var mc = Minecraft.getInstance(); long now = System.currentTimeMillis();
        try {
            if (phase == -1) {
                if (!(mc.screen instanceof TitleScreen)) return;
                deadline = now + 150000; originalZone = TimeZone.getDefault();
                TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Auckland"));
                mc.options.guiScale().set(2); mc.resizeDisplay(); language("ru_ru"); connect(); phase = 0; return;
            }
            if (now > deadline) throw new IllegalStateException("API notification consumer timeout phase=" + phase);
            if (phase == 8) { if (now < next) return; connect(); phase = 9; return; }
            if (mc.player == null || !ServerMenuClient.available()) return;
            if (phase == 0) {
                // A new message must use incremental HUD delivery, not the login digest.
                if (mc.screen != null || !RivetHud.snapshot.has("sequence")) return;
                check(unread() == 0, "API fixture needs a fresh recipient");
                command("seed"); phase = 1; return;
            }
            if (phase == 1) {
                if (!seeded || unread() != 1) return;
                var entries = hud();
                var expected = entries.stream().filter(entry -> entry.notice().title().equals("Посылка готова")).findFirst();
                if (expected.isEmpty()) return;
                check(mc.screen == null, "External notification opened a screen");
                check(expected.get().count() == 1 && expected.get().ids().size() == 1, "Duplicate HTTP publication duplicated the HUD event");
                check(expected.get().notice().body().equals("Ваша посылка готова"), "HUD body was not localized");
                check(entries.stream().noneMatch(entry -> entry.notice().title().contains("Foreign recipient")), "Foreign recipient reached the HUD");
                noticeId = expected.get().notice().id();
                RivetHud.openNotice(expected.get().notice()); phase = 2; return;
            }
            if (phase == 2) {
                if (!(mc.screen instanceof TextScreen screen) || unread() != 0) return;
                check(screen.getTitle().getString().equals("Посылка готова"), "RU notice title missing from actual detail");
                check(field(screen, TextScreen.class, "text").equals("Ваша посылка готова"), "RU notice body missing from actual detail");
                UiGeometryHarness.verify(screen); screen.onClose(); phase = 3; return;
            }
            if (phase == 3) {
                if (!(mc.screen instanceof NotificationPopup popup)) return;
                var row = ownRow(popup, "Посылка готова"); if (row == null) return;
                createdAt = row.get("at").getAsLong();
                check(row.get("read").getAsBoolean(), "Reading detail did not mark the inbox card read");
                // Exercise both actual UI time preferences using a date across a day boundary.
                AccessibilityScreen.serverTime(false);
                check(AccessibilityScreen.zone().getId().equals("Pacific/Auckland")
                    && CommunityScreen.local(-1000).startsWith("01.01.1970 11:59 "), "Local notification time zone is ignored");
                AccessibilityScreen.serverTime(true);
                var expected = java.time.Instant.EPOCH.atZone(java.time.ZoneId.of(Json.str(ServerMenuClient.state, "timezone")))
                    .format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm z"));
                check(CommunityScreen.local(0).equals(expected), "Server notification time preference is ignored");
                AccessibilityScreen.serverTime(false);
                mc.setScreen(null); language("en_us"); mc.options.broadcastOptions(); next = now + 600; phase = 4; return;
            }
            if (phase == 4) { if (now < next) return; command("update"); phase = 5; return; }
            if (phase == 5) {
                if (!updated) return;
                check(unread() == 0, "Updating a read notice made it unread");
                mc.setScreen(new NotificationPopup(null)); phase = 6; return;
            }
            if (phase == 6) {
                if (!(mc.screen instanceof NotificationPopup popup)) return;
                var row = ownRow(popup, "Parcel updated"); if (row == null) return;
                check(row.get("read").getAsBoolean() && row.get("at").getAsLong() == createdAt, "Update reset read state or creation time");
                var button = popup.children().stream().filter(child -> child instanceof NotificationRow)
                    .map(child -> (NotificationRow) child).filter(child -> child.getMessage().getString().equals("Parcel updated")).findFirst();
                check(button.isPresent(), "EN API title did not reach the actual inbox widget"); button.orElseThrow().onPress(); phase = 7; return;
            }
            if (phase == 7) {
                if (!(mc.screen instanceof TextScreen screen)) return;
                check(screen.getTitle().getString().equals("Parcel updated"), "EN detail kept old localization");
                check(field(screen, TextScreen.class, "text").equals("Changed contents"), "EN detail body is stale");
                UiGeometryHarness.verify(screen); mc.setScreen(null); mc.level.disconnect(); mc.disconnect(); next = now + 1000; phase = 8; return;
            }
            if (phase == 9) {
                if (!RivetHud.snapshot.has("sequence")) return;
                check(unread() == 0, "Reconnect lost persisted read state");
                mc.setScreen(new NotificationPopup(null)); phase = 10; return;
            }
            if (phase == 10) {
                if (!(mc.screen instanceof NotificationPopup popup)) return;
                var row = ownRow(popup, "Parcel updated"); if (row == null) return;
                check(row.get("read").getAsBoolean() && row.get("at").getAsLong() == createdAt, "Reconnect changed notification identity/state");
                check(hud().stream().noneMatch(entry -> entry.ids().contains(noticeId)), "Reconnect repeated a read HUD event");
                command("revoke"); phase = 11; return;
            }
            if (phase == 11) {
                if (!revoked || !(mc.screen instanceof NotificationPopup popup)) return;
                var controller = controller(popup); if (controller.busy() || !controller.entries().isEmpty()) return;
                check(!controller.failed() && unread() == 0, "Revoke failed to refresh actual inbox/counter");
                command("expiry"); phase = 12; return;
            }
            if (phase == 12) {
                if (!expirySeeded || unread() != 1 || !(mc.screen instanceof NotificationPopup popup)) return;
                var controller = controller(popup); if (controller.busy() || controller.entries().isEmpty()) return;
                check(!controller.failed() && controller.entries().size() == 1, "Expiring card did not reach the open inbox");
                var row = controller.entries().get(0).getAsJsonObject();
                check(Json.str(row, "title").equals("Temporary parcel") && !row.get("read").getAsBoolean(), "Wrong expiring card/state");
                expiresAt = row.get("expiresAt").getAsLong();
                check(expiresAt > now, "Expiry fixture reached the client after expiration");
                phase = 13; return;
            }
            if (phase == 13) {
                if (!(mc.screen instanceof NotificationPopup popup)) throw new IllegalStateException("Expiry changed the current screen");
                if (now > expiresAt + 15000) throw new IllegalStateException("Expired card remained in the open inbox or HUD");
                var controller = controller(popup);
                if (now < expiresAt || controller.busy() || !controller.entries().isEmpty() || unread() != 0) return;
                check(!controller.failed(), "Expiry invalidation failed to reload the actual inbox");
                command("expired"); phase = 14; return;
            }
            if (phase == 14 && expiryVerified) {
                System.out.println("RIVET_NOTIFICATION_API_OK checks=" + checks + " http=true hud=true inbox=true read=true locales=2 timezones=2 reconnect=true revoke=true expiry=true");
                finish(mc);
            }
        } catch (Throwable failure) {
            System.out.println("RIVET_NOTIFICATION_API_FAILED phase=" + phase); failure.printStackTrace(); finish(mc);
        }
    }
    private static JsonObject ownRow(NotificationPopup popup, String title) throws Exception {
        var controller = controller(popup); if (controller.busy()) return null;
        check(!controller.failed(), "Actual inbox request failed");
        check(controller.entries().size() == 1, "Duplicate or foreign API card reached the inbox");
        var row = controller.entries().get(0).getAsJsonObject();
        check(Json.str(row, "id").equals(noticeId) && Json.str(row, "title").equals(title), "Wrong notification identity or localization");
        return row;
    }
    @SuppressWarnings("unchecked") private static List<HudNoticeQueue.Entry> hud() throws Exception { var method = HudNoticeQueue.class.getDeclaredMethod("all"); method.setAccessible(true); return (List<HudNoticeQueue.Entry>) method.invoke(RivetHud.QUEUE); }
    private static PagedMenuController controller(NotificationPopup popup) throws Exception { return (PagedMenuController) field(popup, NotificationPopup.class, "controller"); }
    private static Object field(Object target, Class<?> owner, String name) throws Exception { var field = owner.getDeclaredField(name); field.setAccessible(true); return field.get(target); }
    private static int unread() { return ServerMenuClient.state.has("unread") ? ServerMenuClient.state.get("unread").getAsInt() : -1; }
    private static void command(String operation) { Minecraft.getInstance().player.connection.sendCommand("notificationApiFixture " + operation); }
    private static void connect() { ConnectScreen.startConnecting(new TitleScreen(), Minecraft.getInstance(), ServerAddress.parseString(address), new ServerData("Notification API test", address, ServerData.Type.OTHER), false, null); }
    private static void language(String language) { var mc = Minecraft.getInstance(); mc.options.languageCode = language; mc.getLanguageManager().setSelected(language); Language.inject(ClientLanguage.loadFrom(mc.getResourceManager(), List.of("en_us", language), false)); }
    private static void finish(Minecraft mc) { done = true; if (originalZone != null) TimeZone.setDefault(originalZone); mc.stop(); }
    private static void check(boolean ok, String message) { checks++; if (!ok) throw new IllegalStateException(message); }
    private NotificationApiHarness() {}
}
