package dev.abros.rivet.client;

import dev.abros.rivet.server.TradeMenu;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.Items;

/** Waits for durable native acknowledgments between actions; no fabricated menu state. */
final class TradeTimingHarness {
    private static int step, operations;
    private static long revision = -1;
    private static boolean pending;
    private static int pendingSlot, retries;
    private static ClickType pendingType;
    private static long sentAt;
    static boolean tick(Minecraft client) throws Exception {
        if (step == 0) { raw(client, "tradeFixture seed"); raw(client, "tradeFixture dropClear"); step++; return false; }
        if (step == 1) { raw(client, "rivet trade RivetTradeB"); step++; return false; }
        if (!(client.player.containerMenu instanceof TradeMenu menu)) return false;
        if (pending) {
            if (menu.revision == revision) {
                // Native controls reject while another owner operation is pending. Retrying a
                // busy click is allowed, but a duplicate commit must still fail the exact checks.
                if (System.nanoTime() - sentAt > 500_000_000L) {
                    if (++retries > 100) throw new IllegalStateException("Native timing requests remain busy");
                    client.gameMode.handleInventoryMouseClick(menu.containerId, pendingSlot, 0, pendingType, client.player); sentAt = System.nanoTime();
                }
                return false;
            }
            if (menu.revision != revision + 1) throw new IllegalStateException("Native timing request was committed more than once");
            pending = false; operations++;
        }
        if (step == 2 || step == 4) {
            if (operations == 20 && step == 2) { raw(client, "tradeFixture timingInventory"); step = 3; return false; }
            if (operations == 220) { raw(client, "tradeFixture timingReportInventory"); step = 5; return false; }
            int slot = menu.getSlot(0).getItem().isEmpty() ? inventory(menu) : 0;
            click(client, menu, slot, ClickType.QUICK_MOVE); return false;
        }
        if (step == 3) { if (ready("inventory")) step = 4; return false; }
        if (step == 5) {
            if (!Files.isRegularFile(Path.of("../trade-timing-inventory.json"))) return false;
            if (client.player.getInventory().countItem(Items.DIAMOND) > 0) { click(client, menu, inventory(menu), ClickType.QUICK_MOVE); return false; }
            if (menu.getSlot(0).getItem().getCount() != 256) throw new IllegalStateException("Native timing baseline lost items");
            operations = 0; step = 6;
        }
        if (step == 6 || step == 8) {
            if (operations == 10 && step == 6) { raw(client, "tradeFixture timingDrop"); step = 7; return false; }
            if (operations == 110) { raw(client, "tradeFixture timingReportDrop"); step = 9; return false; }
            click(client, menu, 0, ClickType.THROW); return false;
        }
        if (step == 7) { if (ready("drop")) step = 8; return false; }
        if (step == 9 && Files.isRegularFile(Path.of("../trade-timing-drop.json"))) {
            Files.writeString(Path.of("../trade-timing-client.json"), "{\"busyRetries\":" + retries + "}"); return true;
        }
        return false;
    }
    private static int inventory(TradeMenu menu) {
        for (int slot = TradeMenu.INVENTORY; slot < TradeMenu.END; slot++) if (menu.getSlot(slot).getItem().is(Items.DIAMOND)) return slot;
        throw new IllegalStateException("Native timing inventory item missing");
    }
    private static boolean ready(String phase) throws Exception { Path file = Path.of("../trade-timing-ready.txt"); return Files.isRegularFile(file) && Files.readString(file).equals(phase); }
    private static void click(Minecraft client, TradeMenu menu, int slot, ClickType type) {
        revision = menu.revision; pending = true; pendingSlot = slot; pendingType = type; sentAt = System.nanoTime();
        client.gameMode.handleInventoryMouseClick(menu.containerId, slot, 0, type, client.player);
    }
    private static void raw(Minecraft client, String command) { client.getConnection().sendCommand(command); }
    private TradeTimingHarness() {}
}
