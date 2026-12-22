package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.TradeBook;
import dev.abros.rivet.core.TradeJournal;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** Explicit worker-owned storage projection. Archive item/component bodies remain in immutable
 * checkpoint/WAL records; queries hydrate only selected deals/audits. No lazy Map is exposed to
 * Minecraft's game thread; the native runtime exposes only pinned per-deal views. */
public final class TradeRepository implements TradeLedger.Reducer, AutoCloseable {
    public record Disk(long journalBytes, long checkpointBytes, long usableBytes) {}
    public record Compacted(int operations, long bytes, boolean more) {}
    private record Address(TradeCheckpoint.Location checkpoint, TradeWal.Location wal, int part) {}
    private record Cached(TradeBook.Deal deal, int weight) {}
    private static final int CREATED = -2;
    private static final long CACHE_BYTES = 16L * 1024 * 1024;
    private final Thread owner = Thread.currentThread();
    private final Path root;
    private final TradeWal wal;
    private TradeCheckpoint checkpoint;
    private final TradeIndex index = new TradeIndex();
    private Map<String, Address> deals = new HashMap<>(), snapshots = new HashMap<>();
    private Map<String, List<Address>> history = new HashMap<>();
    private final Map<String, TradeBook.Item> cursors = new HashMap<>();
    private final Map<String, String> cursorDeals = new HashMap<>();
    private final Map<String, Set<String>> blocked = new HashMap<>();
    private final Set<String> closedInbox = new HashSet<>();
    private final Map<String, TradeBook.Notice> notices = new HashMap<>();
    private final Map<String, Long> delivered = new HashMap<>();
    private final TreeMap<Long, String> pendingNotices = new TreeMap<>();
    private final Map<String, TradeReceipt> initialReceipts = new HashMap<>();
    private final Map<String, TradeJournal.Drop> initialDrops = new HashMap<>();
    private final LinkedHashMap<String, Cached> cache = new LinkedHashMap<>(16, 0.75f, true);
    private TradeLedger ledger;
    private long noticeSequence, lastOrdinal, cachedBytes;
    private boolean meta, closed, failed;

    private TradeRepository(Path root, TradeWal wal, TradeCheckpoint checkpoint) { this.root = root; this.wal = wal; this.checkpoint = checkpoint; }
    public static TradeRepository open(Path root, UUID store, Map<String, String> playerReceipts) throws IOException {
        var checkpoint = TradeCheckpoint.open(root);
        var wal = new TradeWal(root.resolve("wal"), 32L * 1024 * 1024, checkpoint.descriptor().anchor());
        var result = new TradeRepository(root, wal, checkpoint);
        try {
            checkpoint.replayIndexed((entry, at) -> {
                try { result.initial(entry, at); } catch (IOException error) { throw new UncheckedIOException(error); }
            });
            result.validateInitial();
            result.ledger = TradeLedger.open(store, wal, TradeAcknowledgments.open(root, wal), TradePreparation.open(root, wal),
                    result.initialReceipts, result.initialDrops, playerReceipts, result);
            result.initialReceipts.clear(); result.initialDrops.clear();
            return result;
        } catch (IOException | RuntimeException error) {
            try { wal.close(); } catch (IOException close) { error.addSuppressed(close); }
            if (error instanceof UncheckedIOException wrapped) throw wrapped.getCause();
            if (error instanceof IOException io) throw io;
            throw new IOException("Invalid Trade repository projection", error);
        }
    }

    private void initial(TradeCheckpoint.Entry entry, TradeCheckpoint.Location at) throws IOException {
        var value = entry.value(); String key = entry.key(); var address = new Address(at, null, -1);
        switch (entry.table()) {
            case META -> {
                if (meta || !key.equals("book")) throw new IOException("Invalid Trade repository metadata");
                Json.keys(value, "noticeSequence", "lastOrdinal"); noticeSequence = exact(value, "noticeSequence"); lastOrdinal = exact(value, "lastOrdinal"); meta = true;
                if (noticeSequence < 0 || lastOrdinal < 0) throw new IOException("Invalid Trade repository counters");
            }
            case DEAL -> {
                Json.keys(value, "ordinal", "deal"); var deal = decodeDeal(key, value.getAsJsonObject("deal")); long ordinal = exact(value, "ordinal");
                index.update(deal, ordinal); deals.put(key, address);
            }
            case SNAPSHOT -> { decodeSnapshot(key, value); snapshots.put(key, address); }
            case HISTORY -> {
                Json.keys(value, "deal", "ordinal", "audit"); String deal = Json.str(value, "deal"); long ordinal = exact(value, "ordinal");
                var rows = history.computeIfAbsent(deal, ignored -> new ArrayList<>());
                if (ordinal == -1 && key.equals(deal + ":-1") && !value.has("audit") && rows.isEmpty()) break;
                if (ordinal != rows.size() || !key.equals(deal + ":" + ordinal)) throw new IOException("Invalid Trade repository history order");
                var audit = decodeAudit(value.getAsJsonObject("audit"));
                if (!snapshots.containsKey(audit.snapshot())) throw new IOException("Trade history snapshot is missing");
                rows.add(address);
            }
            case CURSOR -> {
                Json.keys(value, "item", "deal");
                if (value.has("item")) cursors.put(key, decodeItem(value.getAsJsonObject("item")));
                if (value.has("deal")) cursorDeals.put(key, Json.str(value, "deal"));
            }
            case BLOCKED -> {
                Json.keys(value, "players"); var players = new HashSet<String>();
                for (var player : value.getAsJsonArray("players")) if (!player.isJsonPrimitive() || !player.getAsJsonPrimitive().isString() || !players.add(player.getAsString()))
                    throw new IOException("Invalid Trade blocked player list");
                blocked.put(key, Set.copyOf(players));
            }
            case INBOX -> { Json.keys(value); closedInbox.add(key); }
            case NOTICE -> { var notice = decodeNotice(value); if (!key.equals(notice.recipient() + ":" + notice.deal())) throw new IOException("Invalid Trade notice key"); notices.put(key, notice); }
            case RECEIPT -> { Json.keys(value, "sequence"); long sequence = exact(value, "sequence"); if (sequence < 0) throw new IOException("Invalid Trade delivery receipt"); delivered.put(key, sequence); }
            case PLAYER_RECEIPT -> { Json.keys(value, "receipt"); initialReceipts.put(key, TradeReceipt.parse(Json.str(value, "receipt"))); }
            case DROP -> {
                Json.keys(value, "entity", "dimension", "chunkX", "chunkZ"); var drop = Json.GSON.fromJson(value, TradeJournal.Drop.class);
                if (!key.equals(drop.entity())) throw new IOException("Invalid Trade drop key"); initialDrops.put(key, drop);
            }
        }
    }
    private void validateInitial() throws IOException {
        if (!meta) throw new IOException("Trade repository metadata is missing");
        var newest = index.administration(null, 1).rows();
        if (!newest.isEmpty() && newest.getFirst().ordinal() > lastOrdinal) throw new IOException("Trade creation counter moved backwards");
        for (var entry : cursorDeals.entrySet()) index.cursor(entry.getKey(), entry.getValue());
        // Old books can contain a player-owned cursor without a deal link. Preserve that item:
        // native menus already display the owner's cursor in any of their trades. A link may
        // only be assigned/removed by a later recorded domain mutation, never guessed here.
        for (String deal : history.keySet()) if (index.get(deal) == null) throw new IOException("Orphan Trade repository history");
        for (var entry : notices.entrySet()) {
            var notice = entry.getValue(); var deal = index.get(notice.deal());
            if (deal == null || !deal.a().equals(notice.recipient()) && !deal.b().equals(notice.recipient()) || notice.sequence() > noticeSequence)
                throw new IOException("Invalid Trade repository notice reference");
            if (notice.sequence() > delivered.getOrDefault(entry.getKey(), 0L)) {
                if (pendingNotices.put(notice.sequence(), entry.getKey()) != null) throw new IOException("Duplicate Trade notice sequence");
            }
        }
    }

    /** Mutable copy of just one deal and its participants' cursors; no archive/history body scan. */
    public TradeBook view(String id) throws IOException {
        owned(); var deal = deal(id); var result = new TradeBook(); result.noticeSequence = noticeSequence; result.deals.put(id, deal);
        for (String who : List.of(deal.a, deal.b)) {
            if (cursors.containsKey(who)) result.cursors.put(who, cursors.get(who));
            if (cursorDeals.containsKey(who)) result.cursorDeals.put(who, cursorDeals.get(who));
        }
        return result;
    }
    public TradeBook.Deal deal(String id) throws IOException {
        owned(); var known = cache.get(id); if (known != null) return copy(known.deal());
        var address = deals.get(id); if (address == null) throw new IllegalArgumentException("trade.denied");
        var value = record(address, TradeCheckpoint.Table.DEAL, id);
        var deal = address.checkpoint() != null || address.part() == CREATED
                ? decodeDeal(id, value.getAsJsonObject("deal")) : TradeMutation.Delta.decode(value).deal();
        cache(id, deal, address); return copy(deal);
    }
    public TradeIndex.Page page(String who, TradeIndex.Tab tab, Long before, int limit) { owned(); return index.page(who, tab, before, limit); }
    public TradeIndex.Page administration(Long before, int limit) { owned(); return index.administration(before, limit); }
    public List<TradeIndex.Metadata> expiring(long now, int limit) { owned(); return index.expiring(now, limit); }
    public int activeOutgoing(String player) { owned(); return index.activeOutgoing(player); }
    public boolean inboxOpen(String player) { owned(); return !closedInbox.contains(player); }
    public boolean blocked(String target, String sender) { owned(); return blocked.getOrDefault(target, Set.of()).contains(sender); }
    public Map<String, TradeBook.Item> cursors() { owned(); return Map.copyOf(cursors); }
    public Map<String, String> cursorDeals() { owned(); return Map.copyOf(cursorDeals); }
    public Map<String, TradeJournal.Drop> rejectedDrops() { owned(); return ledger.rejectedDrops(); }
    public long sequence() throws IOException { owned(); return ledger.stableCut().head().sequence(); }
    public int historySize(String id) { owned(); return history.getOrDefault(id, List.of()).size(); }
    public List<TradeBook.Audit> history(String id, int first, int limit) throws IOException {
        owned(); if (first < 0 || limit < 1 || limit > 100) throw new IllegalArgumentException("trade.denied");
        var rows = history.getOrDefault(id, List.of()); var result = new ArrayList<TradeBook.Audit>();
        for (int i = first; i < rows.size() && result.size() < limit; i++) {
            var address = rows.get(i); var value = record(address, TradeCheckpoint.Table.HISTORY, id + ":" + i);
            result.add(decodeAudit(address.checkpoint() != null ? value.getAsJsonObject("audit") : value.getAsJsonArray("history").get(address.part()).getAsJsonObject()));
        }
        return List.copyOf(result);
    }
    public TradeBook.Snapshot snapshot(String hash) throws IOException {
        owned(); var address = snapshots.get(hash); if (address == null) throw new IllegalArgumentException("trade.changed");
        var value = record(address, TradeCheckpoint.Table.SNAPSHOT, hash);
        return decodeSnapshot(hash, address.checkpoint() != null ? value : value.getAsJsonObject("snapshots").getAsJsonObject(hash));
    }
    public List<TradeBook.Notice> pendingNotices(int limit) {
        owned(); if (limit < 1 || limit > 32) throw new IllegalArgumentException("Invalid Trade notification batch");
        return pendingNotices.values().stream().limit(limit).map(notices::get).toList();
    }

    /** Called by the IO owner after the native adapter resolves authenticated player identities.
     * Active-outgoing limits use metadata; creating a draft never scans archived item bodies. */
    public String create(String a, String nameA, String b, String nameB, long now, long lifetime, int limit,
                         TradeLedger.ReceiptReader reader) throws IOException {
        owned(); TradeMetadataMutation.uuid(a); TradeMetadataMutation.uuid(b);
        if (a.equals(b)) throw new IllegalArgumentException("trade.self");
        if (!inboxOpen(b) || blocked(b, a)) throw new IllegalArgumentException("trade.blocked");
        if (activeOutgoing(a) >= limit) throw new IllegalArgumentException("trade.limit");
        if (now < 0 || lifetime < 1) throw new IllegalArgumentException("Invalid Trade lifetime");
        var draft = new TradeBook().create(a, nameA, b, nameB, false, now, lifetime, 1);
        metadata(TradeMetadataMutation.create(lastOrdinal, draft), reader); return draft.id;
    }
    public void inbox(String owner, boolean open, TradeLedger.ReceiptReader reader) throws IOException {
        owned(); TradeMetadataMutation.uuid(owner); boolean before = inboxOpen(owner);
        if (before != open) metadata(TradeMetadataMutation.inbox(owner, before, open), reader);
    }
    public void block(String owner, String target, boolean value, TradeLedger.ReceiptReader reader) throws IOException {
        owned(); TradeMetadataMutation.uuid(owner); TradeMetadataMutation.uuid(target);
        if (owner.equals(target)) throw new IllegalArgumentException("trade.self");
        boolean before = blocked(owner, target);
        if (before != value) metadata(TradeMetadataMutation.block(owner, target, before, value), reader);
    }
    /** Persist only after NotificationStore's idempotent SQL delivery. A newer coalesced notice
     * stays queued when an older in-flight notice finishes. Repeated completion is a no-op. */
    public void delivered(List<TradeBook.Notice> completed, TradeLedger.ReceiptReader reader) throws IOException {
        owned(); if (completed.isEmpty()) return;
        if (completed.size() > 32) throw new IllegalArgumentException("Invalid Trade delivery batch");
        var sequences = new TreeMap<String, Long>();
        for (var notice : completed) {
            if (notice == null || notice.sequence() < 1) throw new IllegalArgumentException("Invalid Trade delivery receipt");
            sequences.merge(notice.recipient() + ":" + notice.deal(), notice.sequence(), Math::max);
        }
        var receipts = new ArrayList<TradeMetadataMutation.Delivery>();
        for (var entry : sequences.entrySet()) {
            long before = delivered.getOrDefault(entry.getKey(), 0L);
            if (entry.getValue() > before) receipts.add(new TradeMetadataMutation.Delivery(entry.getKey(), before, entry.getValue()));
        }
        if (!receipts.isEmpty()) metadata(TradeMetadataMutation.delivered(receipts), reader);
    }
    private void metadata(TradeMetadataMutation command, TradeLedger.ReceiptReader reader) throws IOException {
        validateMetadata(command);
        var ticket = ledger.prepare(UUID.randomUUID(), "", command.payload(), null, reader);
        ledger.commit(ticket, reader);
    }
    private void validateMetadata(TradeMetadataMutation command) throws IOException {
        switch (command.kind()) {
            case CREATE -> {
                var creation = command.creation();
                if (creation.beforeOrdinal() != lastOrdinal || index.get(creation.deal().id) != null) throw new IOException("Stale Trade creation order");
            }
            case INBOX, BLOCK -> {
                var control = command.control();
                boolean current = command.kind() == TradeMetadataMutation.Kind.INBOX ? inboxOpen(control.owner()) : blocked(control.owner(), control.target());
                if (current != control.before()) throw new IOException("Stale Trade control state");
            }
            case DELIVERED -> {
                for (var receipt : command.deliveries()) {
                    var notice = notices.get(receipt.key());
                    if (delivered.getOrDefault(receipt.key(), 0L) != receipt.before() || notice == null || receipt.sequence() > notice.sequence())
                        throw new IOException("Trade delivery receipt has no matching pending notice");
                }
            }
        }
    }
    private void applyMetadata(TradeMetadataMutation command, TradeWal.Location preparation) throws IOException {
        validateMetadata(command);
        switch (command.kind()) {
            case CREATE -> {
                var creation = command.creation(); var deal = creation.deal(); var address = new Address(null, preparation, CREATED);
                index.update(deal, creation.ordinal()); deals.put(deal.id, address); cache(deal.id, deal, address); lastOrdinal = creation.ordinal();
            }
            case INBOX -> {
                var control = command.control(); if (control.after()) closedInbox.remove(control.owner()); else closedInbox.add(control.owner());
            }
            case BLOCK -> {
                var control = command.control(); var targets = new HashSet<>(blocked.getOrDefault(control.owner(), Set.of()));
                if (control.after()) targets.add(control.target()); else targets.remove(control.target());
                blocked.put(control.owner(), Set.copyOf(targets));
            }
            case DELIVERED -> {
                for (var receipt : command.deliveries()) {
                    delivered.put(receipt.key(), receipt.sequence()); var notice = notices.get(receipt.key());
                    if (notice.sequence() <= receipt.sequence()) pendingNotices.remove(notice.sequence());
                }
            }
        }
    }

    public TradeLedger.Ticket prepare(TradeMutation.Delta change, String player, TradeJournal.Drop drop, TradeLedger.ReceiptReader reader) throws IOException {
        owned(); change.apply(view(change.id())); // Validate before durable preparation or any world effect.
        var payload = new JsonObject(); payload.addProperty("kind", "deal"); payload.add("change", change.payload());
        return ledger.prepare(UUID.randomUUID(), player, payload, drop, reader);
    }
    public void commit(TradeLedger.Ticket ticket, TradeLedger.ReceiptReader reader) throws IOException { owned(); ledger.commit(ticket, reader); }
    public void abort(TradeLedger.Ticket ticket, boolean unmaterialized, TradeLedger.ReceiptReader reader) throws IOException { owned(); ledger.abort(ticket, unmaterialized, reader); }

    /** Sequentially copies unchanged checkpoint records, overlays only changed WAL bodies, then
     * rebinds a staged address projection. No old generation or WAL prefix is deleted here. */
    public TradeCheckpoint.Descriptor checkpoint() throws IOException {
        owned();
        try {
            var next = ledger.checkpointFrom(root, ledger.stableCut(), this::writeCheckpoint);
            adoptCheckpoint(next); return next.descriptor();
        } catch (IOException | RuntimeException error) { failed = true; throw error; }
    }
    /** Worker-only disk observation. It never loads archived item bodies or changes ownership. */
    public Disk disk() throws IOException {
        owned(); long bytes = 0; TradeFiles.requireDirectory(root); TradeFiles.requireDirectory(root.resolve("wal"));
        try (var files = Files.list(root.resolve("wal"))) {
            for (Path path : files.toList()) if (path.getFileName().toString().matches("[0-9]{20}\\.wal")) {
                if (!Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid Trade journal file");
                bytes = Math.addExact(bytes, Files.size(path));
            }
        }
        return new Disk(bytes, checkpoint.descriptor().bytes(), Files.getFileStore(root).getUsableSpace());
    }
    /** Physical retention only: caller may batch work, but may never compact an unresolved transfer. */
    public Compacted compact(int limit) throws IOException {
        owned(); ledger.stableCut();
        try {
            var result = TradeCompaction.prepare(root, wal, checkpoint).remove(limit);
            return new Compacted(result.operations(), result.bytes(), result.more());
        } catch (IOException | RuntimeException error) { failed = true; throw error; }
    }
    private void writeCheckpoint(java.util.function.Consumer<TradeCheckpoint.Entry> sink) throws IOException {
        var meta = new JsonObject(); meta.addProperty("noticeSequence", noticeSequence); meta.addProperty("lastOrdinal", lastOrdinal);
        sink.accept(new TradeCheckpoint.Entry(TradeCheckpoint.Table.META, "book", meta));
        var emptyHistory = new HashSet<String>();
        checkpoint.replayIndexed((entry, at) -> {
            boolean keep = switch (entry.table()) {
                case DEAL -> sameCheckpoint(deals.get(entry.key()), at);
                case SNAPSHOT -> sameCheckpoint(snapshots.get(entry.key()), at);
                case HISTORY -> {
                    String id = Json.str(entry.value(), "deal"); long ordinal = exact(entry.value(), "ordinal"); var rows = history.get(id);
                    if (rows == null) yield false;
                    if (ordinal == -1) { if (rows.isEmpty()) emptyHistory.add(id); yield rows.isEmpty(); }
                    yield ordinal >= 0 && ordinal < rows.size() && sameCheckpoint(rows.get((int) ordinal), at);
                }
                default -> false;
            };
            if (keep) sink.accept(entry);
        });
        var ordered = deals.keySet().stream().sorted(java.util.Comparator.comparingLong(id -> index.get(id).ordinal())).toList();
        for (String id : ordered) if (deals.get(id).wal() != null) {
            var value = new JsonObject(); value.addProperty("ordinal", index.get(id).ordinal()); value.add("deal", Json.GSON.toJsonTree(deal(id)));
            sink.accept(new TradeCheckpoint.Entry(TradeCheckpoint.Table.DEAL, id, value));
        }
        for (String hash : snapshots.keySet().stream().sorted().toList()) if (snapshots.get(hash).wal() != null)
            sink.accept(new TradeCheckpoint.Entry(TradeCheckpoint.Table.SNAPSHOT, hash, Json.GSON.toJsonTree(snapshot(hash)).getAsJsonObject()));
        for (String id : ordered) {
            var rows = history.get(id); if (rows == null) continue;
            if (rows.isEmpty() && !emptyHistory.contains(id)) {
                var value = new JsonObject(); value.addProperty("deal", id); value.addProperty("ordinal", -1);
                sink.accept(new TradeCheckpoint.Entry(TradeCheckpoint.Table.HISTORY, id + ":-1", value));
            }
            for (int ordinal = 0; ordinal < rows.size(); ordinal++) if (rows.get(ordinal).wal() != null) {
                var value = new JsonObject(); value.addProperty("deal", id); value.addProperty("ordinal", ordinal);
                value.add("audit", Json.GSON.toJsonTree(history(id, ordinal, 1).getFirst()));
                sink.accept(new TradeCheckpoint.Entry(TradeCheckpoint.Table.HISTORY, id + ":" + ordinal, value));
            }
        }
        var owners = new HashSet<>(cursors.keySet()); owners.addAll(cursorDeals.keySet());
        for (String owner : owners.stream().sorted().toList()) {
            var value = new JsonObject(); if (cursors.containsKey(owner)) value.add("item", Json.GSON.toJsonTree(cursors.get(owner)));
            if (cursorDeals.containsKey(owner)) value.addProperty("deal", cursorDeals.get(owner));
            sink.accept(new TradeCheckpoint.Entry(TradeCheckpoint.Table.CURSOR, owner, value));
        }
        for (String owner : blocked.keySet().stream().sorted().toList()) {
            var value = new JsonObject(); value.add("players", Json.GSON.toJsonTree(blocked.get(owner).stream().sorted().toList()));
            sink.accept(new TradeCheckpoint.Entry(TradeCheckpoint.Table.BLOCKED, owner, value));
        }
        for (String owner : closedInbox.stream().sorted().toList()) sink.accept(new TradeCheckpoint.Entry(TradeCheckpoint.Table.INBOX, owner, new JsonObject()));
        for (var entry : notices.entrySet().stream().sorted(java.util.Comparator.comparingLong(value -> value.getValue().sequence())).toList())
            sink.accept(new TradeCheckpoint.Entry(TradeCheckpoint.Table.NOTICE, entry.getKey(), Json.GSON.toJsonTree(entry.getValue()).getAsJsonObject()));
        for (String key : delivered.keySet().stream().sorted().toList()) {
            var value = new JsonObject(); value.addProperty("sequence", delivered.get(key));
            sink.accept(new TradeCheckpoint.Entry(TradeCheckpoint.Table.RECEIPT, key, value));
        }
    }
    private static boolean sameCheckpoint(Address address, TradeCheckpoint.Location at) { return address != null && at.equals(address.checkpoint()); }
    private void adoptCheckpoint(TradeCheckpoint next) throws IOException {
        var nextDeals = new HashMap<String, Address>(); var nextSnapshots = new HashMap<String, Address>();
        var nextHistory = new HashMap<String, List<Address>>(); boolean[] metadata = {false};
        try {
            next.replayIndexed((entry, at) -> {
                var address = new Address(at, null, -1);
                switch (entry.table()) {
                    case META -> {
                        if (!entry.key().equals("book") || exact(entry.value(), "noticeSequence") != noticeSequence || exact(entry.value(), "lastOrdinal") != lastOrdinal)
                            throw new IllegalArgumentException("Checkpoint changed Trade metadata");
                        metadata[0] = true;
                    }
                    case DEAL -> {
                        var expected = index.get(entry.key());
                        if (expected == null || exact(entry.value(), "ordinal") != expected.ordinal()) throw new IllegalArgumentException("Checkpoint changed Trade creation order");
                        nextDeals.put(entry.key(), address);
                    }
                    case SNAPSHOT -> nextSnapshots.put(entry.key(), address);
                    case HISTORY -> {
                        String id = Json.str(entry.value(), "deal"); long ordinal = exact(entry.value(), "ordinal");
                        var rows = nextHistory.computeIfAbsent(id, ignored -> new ArrayList<>());
                        if (ordinal == -1 && rows.isEmpty() && entry.key().equals(id + ":-1")) break;
                        if (ordinal != rows.size() || !entry.key().equals(id + ":" + ordinal)) throw new IllegalArgumentException("Checkpoint changed Trade history order");
                        rows.add(address);
                    }
                    default -> { }
                }
            });
            if (!metadata[0] || !nextDeals.keySet().equals(deals.keySet()) || !nextSnapshots.keySet().equals(snapshots.keySet())
                    || !nextHistory.keySet().equals(history.keySet())) throw new IOException("Checkpoint changed Trade record membership");
            for (var entry : history.entrySet()) if (entry.getValue().size() != nextHistory.get(entry.getKey()).size()) throw new IOException("Checkpoint changed Trade history count");
            checkpoint = next; deals = nextDeals; snapshots = nextSnapshots; history = nextHistory;
            cache.clear(); cachedBytes = 0;
        } catch (RuntimeException invalid) { throw new IOException("Invalid Trade checkpoint address projection", invalid); }
    }

    @Override public void commit(UUID transaction, JsonObject mutation, TradeWal.Location preparation) throws IOException {
        owned(); Json.keys(mutation, "kind", "change");
        if (!Json.str(mutation, "kind").equals("deal")) { applyMetadata(TradeMetadataMutation.decode(mutation), preparation); return; }
        var value = mutation.getAsJsonObject("change"); var change = TradeMutation.Delta.decode(value); String id = change.id();
        var view = view(id); change.apply(view); var deal = view.deals.get(id); var current = index.get(id);
        if (current == null) throw new IOException("Trade mutation has no previous deal");
        var address = new Address(null, preparation, -1);
        index.update(deal, current.ordinal()); deals.put(id, address); cache(id, deal, address);
        for (String who : List.of(deal.a, deal.b)) {
            if (view.cursors.containsKey(who)) cursors.put(who, view.cursors.get(who)); else cursors.remove(who);
            if (view.cursorDeals.containsKey(who)) cursorDeals.put(who, view.cursorDeals.get(who)); else cursorDeals.remove(who);
            index.cursor(who, cursorDeals.get(who));
        }
        var additions = value.getAsJsonArray("history");
        if (!additions.isEmpty()) {
            var rows = history.computeIfAbsent(id, ignored -> new ArrayList<>());
            for (int i = 0; i < additions.size(); i++) rows.add(new Address(null, preparation, i));
        }
        for (String hash : value.getAsJsonObject("snapshots").keySet()) snapshots.putIfAbsent(hash, address);
        for (var entry : view.notices.entrySet()) {
            var previous = notices.put(entry.getKey(), entry.getValue()); if (previous != null) pendingNotices.remove(previous.sequence());
            if (entry.getValue().sequence() > delivered.getOrDefault(entry.getKey(), 0L)) pendingNotices.put(entry.getValue().sequence(), entry.getKey());
        }
        noticeSequence = view.noticeSequence;
    }
    @Override public void rejectDrop(TradeJournal.Drop drop) { owned(); /* Ledger owns the durable rejection projection. */ }

    private JsonObject record(Address address, TradeCheckpoint.Table table, String key) throws IOException {
        if (address.checkpoint() != null) {
            var entry = checkpoint.read(address.checkpoint());
            if (entry.table() != table || !entry.key().equals(key)) throw new IOException("Trade checkpoint index selected another record");
            return entry.value();
        }
        var entry = wal.read(address.wal());
        if (entry.kind() != TradeWal.Kind.PREPARE) throw new IOException("Trade body index does not point at a preparation");
        var mutation = entry.payload().getAsJsonObject("mutation"); Json.keys(mutation, "kind", "change");
        String kind = Json.str(mutation, "kind");
        if (address.part() == CREATED) {
            if (!kind.equals("create") || table != TradeCheckpoint.Table.DEAL) throw new IOException("Trade creation index points at another operation");
            var creation = TradeMetadataMutation.decode(mutation).creation();
            if (!key.equals(creation.deal().id)) throw new IOException("Trade creation index selected another deal");
            return mutation.getAsJsonObject("change");
        }
        if (!kind.equals("deal")) throw new IOException("Trade body index points at another operation");
        var change = mutation.getAsJsonObject("change");
        if (table == TradeCheckpoint.Table.DEAL && !key.equals(Json.str(change, "id"))) throw new IOException("Trade body index selected another deal");
        if (table == TradeCheckpoint.Table.HISTORY && !key.startsWith(Json.str(change, "id") + ":")) throw new IOException("Trade body index selected another history");
        return change;
    }
    private void cache(String id, TradeBook.Deal deal, Address address) {
        var previous = cache.remove(id); if (previous != null) cachedBytes -= previous.weight();
        int weight = address.checkpoint() != null ? address.checkpoint().length() : address.wal().length();
        if (weight > CACHE_BYTES) return;
        cache.put(id, new Cached(deal, weight)); cachedBytes += weight;
        while (cache.size() > 64 || cachedBytes > CACHE_BYTES) {
            var iterator = cache.entrySet().iterator(); var oldest = iterator.next(); cachedBytes -= oldest.getValue().weight(); iterator.remove();
        }
    }
    private static TradeBook.Deal copy(TradeBook.Deal deal) { return Json.GSON.fromJson(Json.GSON.toJsonTree(deal), TradeBook.Deal.class); }
    private static TradeBook.Deal decodeDeal(String id, JsonObject value) throws IOException {
        var root = new JsonObject(); var deals = new JsonObject(); deals.add(id, value); root.add("deals", deals);
        return TradeSnapshotCodec.legacy(root).deals.get(id);
    }
    private static TradeBook.Item decodeItem(JsonObject value) throws IOException {
        var root = new JsonObject(); var cursors = new JsonObject(); cursors.add("fixture", value); root.add("cursors", cursors);
        return TradeSnapshotCodec.legacy(root).cursors.get("fixture");
    }
    private static TradeBook.Snapshot decodeSnapshot(String key, JsonObject value) throws IOException {
        var root = new JsonObject(); var snapshots = new JsonObject(); snapshots.add(key, value); root.add("snapshots", snapshots);
        var snapshot = TradeSnapshotCodec.legacy(root).snapshots.get(key);
        if (!key.equals(TradeFiles.hash(Json.GSON.toJson(snapshot).getBytes(java.nio.charset.StandardCharsets.UTF_8)))) throw new IOException("Trade snapshot identity mismatch");
        return new TradeBook.Snapshot(List.copyOf(snapshot.left()), List.copyOf(snapshot.right()));
    }
    private static TradeBook.Audit decodeAudit(JsonObject value) throws IOException {
        try {
            Json.keys(value, "at", "actor", "action", "reason", "revision", "snapshot", "remainingA", "remainingB");
            return new TradeBook.Audit(exact(value, "at"), Json.str(value, "actor"), Json.str(value, "action"), Json.str(value, "reason"),
                    exact(value, "revision"), Json.str(value, "snapshot"), exact(value, "remainingA"), exact(value, "remainingB"));
        } catch (RuntimeException invalid) { throw new IOException("Invalid Trade audit record", invalid); }
    }
    private static TradeBook.Notice decodeNotice(JsonObject value) throws IOException {
        try {
            Json.keys(value, "recipient", "deal", "other", "event", "sequence"); long sequence = exact(value, "sequence");
            if (sequence < 1) throw new IOException("Invalid Trade notice sequence");
            return new TradeBook.Notice(Json.str(value, "recipient"), Json.str(value, "deal"), Json.str(value, "other"), Json.str(value, "event"), sequence);
        } catch (RuntimeException invalid) { throw new IOException("Invalid Trade notice record", invalid); }
    }
    private static long exact(JsonObject value, String field) {
        if (!value.getAsJsonPrimitive(field).isNumber()) throw new IllegalArgumentException("Invalid Trade integer type");
        return value.get(field).getAsBigDecimal().longValueExact();
    }
    private void owned() { if (closed || failed || Thread.currentThread() != owner) throw new IllegalStateException("Trade repository is unavailable or accessed outside its IO worker"); }
    @Override public void close() throws IOException {
        if (closed) return;
        if (Thread.currentThread() != owner && owner.isAlive()) throw new IllegalStateException("Trade IO worker must stop before its repository closes");
        closed = true; cache.clear(); wal.close();
    }
}
