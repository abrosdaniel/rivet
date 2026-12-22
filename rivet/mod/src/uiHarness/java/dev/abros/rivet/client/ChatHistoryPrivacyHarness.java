package dev.abros.rivet.client;

import java.util.List;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Actual login replay, then a second production replay with armed optional-mod state. */
@EventBusSubscriber(modid = "rivet", value = Dist.CLIENT)
public final class ChatHistoryPrivacyHarness {
    private static long joined, deadline, next;
    private static int phase, checks, replayEvents;
    private static boolean done, armed;
    private static Class<?> brewin;
    private static int oldLevel;
    private static long oldSeed;
    private static boolean oldGenerated;
    private static final String PREFIX = "RIVET_Q24_HISTORY_";
    @SubscribeEvent public static void chat(net.neoforged.neoforge.client.event.ClientChatReceivedEvent event) {
        if (System.getenv("RIVET_CHAT_PRIVACY_MODE") != null && event.getMessage().getString().contains(PREFIX)) replayEvents++;
    }
    @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event) {
        String mode = System.getenv("RIVET_CHAT_PRIVACY_MODE"); if (mode == null || done) return;
        var mc = Minecraft.getInstance(); long now = System.currentTimeMillis();
        try {
            if (deadline == 0) deadline = now + 60000;
            if (now > deadline) throw new IllegalStateException("History privacy deadline phase=" + phase);
            if (mc.player == null || !ServerMenuClient.supports("chat-history")) return;
            if (joined == 0) joined = now;
            if (phase == 0) {
                if (now - joined < 3000 || !ready(mode)) return;
                verify(mode);
                check(replayEvents == 0, "Login replay entered live chat events");
                brewin = Class.forName("umpaz.brewinandchewin.client.utility.BnCClientTextUtils");
                oldLevel = brewin.getField("tipsyMessageLevel").getInt(null);
                oldSeed = brewin.getField("randomSeed").getLong(null);
                oldGenerated = brewin.getField("generatedRandom").getBoolean(null);
                brewin.getField("tipsyMessageLevel").setInt(null, 4);
                brewin.getField("randomSeed").setLong(null, 987654321L);
                brewin.getField("generatedRandom").setBoolean(null, true); armed = true;
                mc.gui.getChat().clearMessages(false); ClientChat.reset();
                mc.player.connection.sendCommand("chatPrivacyFixture replay"); next = now + 3000; phase = 1; return;
            }
            if (phase == 1) {
                if (now < next || !ready(mode)) return;
                verify(mode);
                check(replayEvents == 0, "History replay entered live effects a second time");
                check(brewin.getField("tipsyMessageLevel").getInt(null) == 4
                    && brewin.getField("randomSeed").getLong(null) == 987654321L
                    && brewin.getField("generatedRandom").getBoolean(null), "Replay consumed B&C signed-chat effect state");
                restore();
                if (mode.equals("member")) {
                    mc.player.connection.sendChat("#HistoryPrivacy: RIVET_Q24_PRIVATE_GROUP_LOG_PROBE");
                    mc.player.connection.sendCommand("rivet chat local RIVET_Q24_PRIVATE_LOCAL_LOG_PROBE");
                    next = now + 3000; phase = 2; return;
                }
                pass(mode, mc); return;
            }
            if (phase == 2 && now >= next) {
                var messages = rows();
                if (List.of("GROUP", "LOCAL").stream().anyMatch(channel -> messages.stream().noneMatch(row -> row.content().getString().contains("RIVET_Q24_PRIVATE_" + channel + "_LOG_PROBE")))) return;
                for (String channel : List.of("GROUP", "LOCAL")) check(messages.stream().anyMatch(row -> row.content().getString().contains("RIVET_Q24_PRIVATE_" + channel + "_LOG_PROBE")), "Actual private channel delivery missing");
                pass(mode, mc);
            }
        } catch (Throwable failure) { System.out.println("RIVET_CHAT_PRIVACY_FAILED mode=" + mode + " phase=" + phase); failure.printStackTrace(); done = true; restore(); mc.stop(); }
    }
    // Wait for bounded delivery under load; exact identity/order/privacy checks still run below.
    private static boolean ready(String mode) { return rows().stream().filter(row -> row.content().getString().contains(PREFIX)).count() >= (mode.equals("member") ? 3 : 2); }
    private static void verify(String mode) throws Exception {
        var expected = switch (mode) {
            case "member" -> List.of("GROUP", "MEMBER", "GLOBAL");
            case "outsider" -> List.of("OUTSIDE", "GLOBAL");
            case "revoked" -> List.of("MEMBER", "GLOBAL");
            default -> throw new IllegalArgumentException("Unknown history privacy mode");
        };
        var messages = rows().stream().filter(row -> row.content().getString().contains(PREFIX)).toList();
        check(messages.stream().map(row -> row.content().getString()).toList().equals(expected.stream().map(suffix -> PREFIX + suffix).toList()), "Wrong actual history audience/order/duplicate/effect");
        check(messages.stream().allMatch(row -> row.signature() == null), "History forged a native signature");
        var field = net.minecraft.client.gui.components.ChatComponent.class.getDeclaredField("trimmedMessages"); field.setAccessible(true);
        @SuppressWarnings("unchecked") var visible = (List<net.minecraft.client.GuiMessage.Line>) field.get(Minecraft.getInstance().gui.getChat());
        var rendered = new StringBuilder(); for (var line : visible) line.content().accept((index, style, code) -> { rendered.appendCodePoint(code); return true; });
        for (String suffix : List.of("GLOBAL", "MEMBER", "OUTSIDE", "GROUP")) check(rendered.toString().contains(PREFIX + suffix) == expected.contains(suffix), "Visible history audience mismatch");
    }
    private static List<net.minecraft.client.GuiMessage> rows() { return ((dev.abros.rivet.mixin.ChatHistoryAccessor) Minecraft.getInstance().gui.getChat()).rivet$messages(); }
    private static void pass(String mode, Minecraft mc) { System.out.println("RIVET_CHAT_PRIVACY_OK mode=" + mode + " checks=" + checks + " login=true repeat=true liveEvents=0 brewinState=preserved"); done = true; mc.stop(); }
    private static void restore() { if (!armed) return; armed = false; try { brewin.getField("tipsyMessageLevel").setInt(null, oldLevel); brewin.getField("randomSeed").setLong(null, oldSeed); brewin.getField("generatedRandom").setBoolean(null, oldGenerated); } catch (Exception failure) { throw new IllegalStateException(failure); } }
    private static void check(boolean ok, String message) { checks++; if (!ok) throw new IllegalStateException(message); }
    private ChatHistoryPrivacyHarness() {}
}
