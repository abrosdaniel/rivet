package dev.abros.rivet.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.abros.rivet.core.TradeBook;
import dev.abros.rivet.core.trade.TradeIndex;
import dev.abros.rivet.core.trade.TradeRepository;
import dev.abros.rivet.network.TradeWire;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;

/** IO builds bounded detached pages; only game-thread formatting decodes native item previews. */
final class TradeRuntimeViews {
    record Page(long sequence, List<TradeBook.Deal> deals, boolean more, boolean inbox, String cursorDeal) {}
    record Detail(long sequence, TradeBook.Deal deal, int event, int page, int historySize,
                  List<TradeBook.Audit> history, int historyFirst, TradeBook.Audit selected,
                  List<TradeBook.Item> left, List<TradeBook.Item> right) {}
    record Message(JsonObject body, List<TradeWire.Change> icons) {}

    static Page page(TradeRepository repository, String owner, int tab, int page, boolean admin) throws IOException {
        int size = admin ? 12 : 10;
        if (page < 0 || page > 100000 || !admin && (tab < 0 || tab > 2)) throw new IllegalArgumentException("trade.denied");
        var kind = tab == 0 ? TradeIndex.Tab.INCOMING : tab == 1 ? TradeIndex.Tab.OUTGOING : TradeIndex.Tab.CLOSED;
        Long before = null; TradeIndex.Page selected;
        // Legacy wire requests an integer page. Traverse metadata boundaries only; archive item
        // bodies are hydrated solely for the selected page. No full-book list/copy is constructed.
        for (int i = 0; ; i++) {
            selected = admin ? repository.administration(before, size) : repository.page(owner, kind, before, size);
            if (i == page) break;
            if (selected.next() == null) return new Page(repository.sequence(), List.of(), false, repository.inboxOpen(owner), repository.cursorDeals().get(owner));
            before = selected.next();
        }
        var deals = new ArrayList<TradeBook.Deal>(selected.rows().size());
        for (var row : selected.rows()) deals.add(repository.deal(row.id()));
        return new Page(repository.sequence(), List.copyOf(deals), selected.next() != null, repository.inboxOpen(owner), repository.cursorDeals().get(owner));
    }
    static Detail detail(TradeRepository repository, String id, int event, int page) throws IOException {
        if (event < -2 || page < 0 || page > 100000) throw new IllegalArgumentException("trade.denied");
        var deal = repository.deal(id); int total = repository.historySize(id), first = 0;
        List<TradeBook.Audit> history = List.of(); TradeBook.Audit selected = null;
        List<TradeBook.Item> left = deal.left, right = deal.right;
        if (event == -2) {
            int end = Math.max(0, total - page * 12); first = Math.max(0, end - 12);
            history = end > first ? repository.history(id, first, end - first) : List.of();
        } else if (event >= 0) {
            if (event >= total) throw new IllegalArgumentException("trade.changed");
            selected = repository.history(id, event, 1).getFirst(); var snapshot = repository.snapshot(selected.snapshot());
            left = snapshot.left(); right = snapshot.right();
        }
        return new Detail(repository.sequence(), deal, event, page, total, history, first, selected, List.copyOf(left), List.copyOf(right));
    }
    static JsonObject playerList(ServerPlayer player, Page page, int tab, int number) {
        var result = new JsonObject(); result.addProperty("kind", "list"); result.addProperty("enabled", ServerDatabase.settings().flag("trade.enabled"));
        result.addProperty("tab", tab); result.addProperty("page", number); result.addProperty("inbox", page.inbox()); result.addProperty("more", page.more());
        var rows = new JsonArray(); String who = player.getStringUUID();
        for (var deal : page.deals()) {
            String other = deal.a.equals(who) ? deal.b : deal.a; var row = basic(deal);
            row.addProperty("uuid", other); row.addProperty("name", deal.a.equals(who) ? deal.nameB : deal.nameA);
            row.addProperty("online", player.server.getPlayerList().getPlayer(UUID.fromString(other)) != null); row.addProperty("incoming", deal.b.equals(who));
            String attention = deal.frozenAt > 0 ? "frozen" : !deal.active() ? (deal.items(who).isEmpty() && !deal.id.equals(page.cursorDeal()) ? deal.status : "collect")
                    : deal.status.equals("draft") || deal.dirty(who) ? "draft" : deal.dirty(other) ? "editing" : deal.accepted(who) ? "waiting" : "decision";
            row.addProperty("attention", attention); var give = deal.active() ? deal.items(who) : deal.published(who); var receive = deal.published(other);
            row.addProperty("giveCount", give.size()); row.addProperty("receiveCount", receive.size());
            row.add("give", ServerTrades.previews(give, player)); row.add("receive", ServerTrades.previews(receive, player)); rows.add(row);
        }
        result.add("rows", rows); return result;
    }
    static Message adminList(ServerPlayer player, Page page, int number) {
        var result = state("list", number); result.addProperty("more", page.more()); var rows = new JsonArray();
        for (var deal : page.deals()) {
            var row = basic(deal); row.addProperty("name", deal.nameA + " ↔ " + deal.nameB); row.addProperty("uuid", deal.a); row.addProperty("uuidB", deal.b);
            row.addProperty("nameA", deal.nameA); row.addProperty("nameB", deal.nameB); row.addProperty("online", false);
            row.addProperty("status", deal.frozenAt > 0 ? "frozen" : deal.status); row.addProperty("attention", deal.frozenAt > 0 ? "frozen" : deal.status);
            var left = deal.published(deal.a); var right = deal.published(deal.b); row.addProperty("giveCount", left.size()); row.addProperty("receiveCount", right.size());
            row.add("give", ServerTrades.previews(left, player)); row.add("receive", ServerTrades.previews(right, player)); rows.add(row);
        }
        result.add("rows", rows); return new Message(result, List.of());
    }
    static Message adminDetail(ServerPlayer player, Detail detail) {
        var deal = detail.deal(); var result = state(detail.event() == -2 ? "history" : "detail", detail.page());
        result.addProperty("id", deal.id); result.addProperty("createdAt", deal.createdAt); result.addProperty("name", deal.nameA + " ↔ " + deal.nameB);
        result.addProperty("nameA", deal.nameA); result.addProperty("nameB", deal.nameB); result.addProperty("uuidA", deal.a); result.addProperty("uuidB", deal.b);
        result.addProperty("revision", deal.revision); result.addProperty("event", detail.event()); result.addProperty("active", deal.active()); result.addProperty("frozen", deal.frozenAt > 0);
        result.addProperty("freeze", ServerCommands.allowed(player, "rivet.trade.freeze")); result.addProperty("cancel", ServerCommands.allowed(player, "rivet.trade.cancel"));
        var rows = new JsonArray(); var icons = new ArrayList<TradeWire.Change>();
        if (detail.event() == -2) {
            result.addProperty("pages", Math.max(1, (detail.historySize() + 11) / 12)); result.addProperty("more", detail.historyFirst() > 0);
            for (int i = detail.history().size() - 1; i >= 0; i--) {
                var audit = detail.history().get(i); var row = new JsonObject(); row.addProperty("event", detail.historyFirst() + i); row.addProperty("at", audit.at());
                row.addProperty("actor", audit.actor().equals(deal.a) ? deal.nameA : audit.actor().equals(deal.b) ? deal.nameB : audit.actor());
                row.addProperty("action", audit.action()); row.addProperty("reason", audit.reason()); rows.add(row);
            }
        } else {
            if (detail.selected() != null) { result.addProperty("action", detail.selected().action()); result.addProperty("reason", detail.selected().reason()); }
            int count = Math.max(detail.left().size(), detail.right().size()); result.addProperty("pages", Math.max(1, (count + 11) / 12)); result.addProperty("more", (long) (detail.page() + 1) * 12 < count);
            for (int side = 0; side < 2; side++) {
                var items = side == 0 ? detail.left() : detail.right();
                for (int i = detail.page() * 12; i < Math.min(items.size(), (detail.page() + 1) * 12); i++) {
                    var item = items.get(i); var row = new JsonObject(); row.addProperty("owner", side == 0 ? deal.nameA : deal.nameB); row.addProperty("side", side); row.addProperty("slot", i % 12); row.addProperty("count", item.count()); rows.add(row);
                    icons.add(new TradeWire.Change(side * 24 + i % 12, TradeItems.decode(item, player.registryAccess()), 0, item.count()));
                }
            }
        }
        result.add("rows", rows); return new Message(result, List.copyOf(icons));
    }
    private static JsonObject basic(TradeBook.Deal deal) { var row = new JsonObject(); row.addProperty("id", deal.id); row.addProperty("createdAt", deal.createdAt); row.addProperty("status", deal.status); row.addProperty("expires", deal.expires); return row; }
    private static JsonObject state(String mode, int page) { var result = new JsonObject(); result.addProperty("kind", "tradeAdmin"); result.addProperty("mode", mode); result.addProperty("page", page); return result; }
    private TradeRuntimeViews() {}
}
