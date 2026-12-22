package dev.abros.rivet.client;

import com.google.gson.*;
import dev.abros.rivet.core.map.*;
import dev.abros.rivet.server.TradeMenu;
import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.*;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.*;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ScreenEvent;

/** Actual connected consumers; deterministic fixture data and underlay are outside measured draws. */
@EventBusSubscriber(modid = "rivet", value = Dist.CLIENT)
public final class UiConsumerHarness {
    private static final String ADDRESS = System.getenv("RIVET_UI_CONSUMER_ADDRESS");
    private static final String[] SCENES = {"worldmap-4096", "trade-cards", "trade-review-hover", "tab-hud", "tab-hover-scroll"};
    private static final String[] METRICS = {"renderWallNanos", "renderCpuNanos", "renderAllocatedBytes", "frameIntervalNanos", "supportJni", "advanceLoads", "glyphStrings", "batches", "commands", "glSnapshots", "nativeFlushes", "skiaDrawNanos"};
    private static final int WARM = 120, MEASURE = 240;
    private static final com.sun.management.ThreadMXBean THREADS = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final long[][] samples = new long[METRICS.length][MEASURE];
    private static final JsonArray results = new JsonArray();
    private static final List<PlayerInfo> players = new ArrayList<>();
    private static final Map<UUID, JsonObject> tabMetadata = new HashMap<>();
    private static final JsonObject loadedClasses = new JsonObject();
    private static Screen target;
    private static boolean started, done, rendering, terrainPrimed;
    private static int phase, ticks, scene, frame, settlingFrames, stableChecks;
    private static long deadline, start, cpuStart, allocatedStart, lastStart, interval;
    private static String glyphPixels, warmPixels, warmState, dataset, settlingPixels;
    private static Object originalMarkers;

    @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event) {
        if (ADDRESS == null || done || !started) return;
        try {
            var mc = Minecraft.getInstance();
            check(System.currentTimeMillis() < deadline, "Consumer deadline phase=" + phase + " scene=" + scene);
            if (mc.player == null || !ServerMenuClient.available() || !WorldMapClient.ready() || !WorldMapClient.markersReady()) return;
            mc.getToasts().clear(); RivetHud.QUEUE.clear();
            mc.player.setYRot(0); mc.player.setXRot(0);
            if (phase == 0) { command("seed"); phase = 1; }
            else if (phase == 1 && mc.screen instanceof TradeListScreen list) {
                checkCards(list, false); dataset = rows(list).toString();
                // Initial sampling, texture decoding and synchronization complete before a screen is measured.
                mc.setScreen(null); phase = 2; ticks = 0;
            } else if (phase == 2 && ++ticks >= 120) { setupMap(); WorldMapClient.resample(); show(); phase = 7; }
            else if (phase == 4 && mc.screen instanceof TradeListScreen list) {
                checkCards(list, false); check(rows(list).toString().equals(dataset), "Trade dataset changed within the run");
                list.keyPressed(269, 0, 0); phase = 5;
            } else if (phase == 5 && mc.screen instanceof TradeListScreen list && rows(list).size() == 14) {
                checkCards(list, true); list.keyPressed(268, 0, 0); target = list; begin(); phase = 3;
            } else if (phase == 6 && mc.screen instanceof TradeScreen screen && mc.player.containerMenu instanceof TradeMenu menu) {
                var change = menu.changes.get(TradeMenu.STRIDE);
                if (change == null) return;
                check(menu.getSlot(0).getItem().getCount() == 128 && menu.getSlot(TradeMenu.STRIDE).getItem().getCount() == 3000,
                        "Actual Trade payload lost exact quantities");
                check(change.before().getCount() == 64 && change.after().getCount() == 3000, "Published change tooltip lost its baseline");
                if (!screen.rivetStyle()) {
                    TradeAppearance.toggle(); screen.update();
                }
                target = screen; begin(); phase = 3;
            }
            if (phase == 3 || phase == 7) mouse();
        } catch (Throwable failure) { fail(failure); }
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST) public static void before(ScreenEvent.Render.Pre event) {
        if (ADDRESS == null || done || phase != 3 && phase != 7 || event.getScreen() != target) return;
        try {
            var graphics = event.getGuiGraphics();
            if (scene >= 3) stabilizeTab();
            // Exclude the changing 3D world from UI-only pixels and timings, as in the title-screen benchmark.
            graphics.fill(0, 0, target.width, target.height, 0xff18212b); graphics.flush();
            if (phase == 7) return;
            UiRenderMetrics.reset(); allocatedStart = THREADS.getCurrentThreadAllocatedBytes(); cpuStart = THREADS.getCurrentThreadCpuTime();
            start = System.nanoTime(); interval = lastStart == 0 ? 0 : start - lastStart; lastStart = start; rendering = true;
        } catch (Throwable failure) { fail(failure); }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST) public static void after(ScreenEvent.Render.Post event) {
        if (ADDRESS == null || done) return;
        try {
            var mc = Minecraft.getInstance(); var graphics = event.getGuiGraphics();
            if (!started) {
                if (!(mc.screen instanceof TitleScreen)) return;
                new VisualMatrixHarness.Frame(0, 2, false, 0).apply();
                verifyLoadedClasses();
                UiFontContracts.verify(graphics); glyphPixels = UiTextCacheContracts.sample(graphics);
                THREADS.setThreadAllocatedMemoryEnabled(true); THREADS.setThreadCpuTimeEnabled(true);
                started = true; deadline = System.currentTimeMillis() + 240000;
                mc.options.pauseOnLostFocus = false;
                ConnectScreen.startConnecting(mc.screen, mc, ServerAddress.parseString(ADDRESS), new ServerData("UI consumers", ADDRESS, ServerData.Type.OTHER), false, null);
                return;
            }
            if (phase == 7 && event.getScreen() == target) {
                UiCanvas.flush(graphics);
                if (++settlingFrames % 15 != 0) return;
                String currentPixels = pixels();
                stableChecks = mapReady() && currentPixels.equals(settlingPixels) ? stableChecks + 1 : 0;
                settlingPixels = currentPixels;
                if (stableChecks >= 5) {
                    if (!terrainPrimed) {
                        terrainPrimed = true; WorldMapClient.resample(); stableChecks = 0; settlingPixels = null; return;
                    }
                    verifyTerrain();
                    begin(); phase = 3; System.out.println("RIVET_UI_CONSUMER_MAP_READY frames=" + settlingFrames);
                }
                return;
            }
            if (!rendering || phase != 3 || event.getScreen() != target) return;
            rendering = false; UiCanvas.flush(graphics);
            long wall = System.nanoTime() - start, cpu = THREADS.getCurrentThreadCpuTime() - cpuStart, allocated = THREADS.getCurrentThreadAllocatedBytes() - allocatedStart;
            if (frame >= WARM) {
                int row = frame - WARM; samples[0][row] = wall; samples[1][row] = cpu; samples[2][row] = allocated; samples[3][row] = interval;
                long[] counts = UiRenderMetrics.snapshot(); for (int i = 0; i < counts.length; i++) samples[i + 4][row] = counts[i];
            }
            check(!UiCanvas.active(), "Consumer leaked Rivet font scope");
            // Allow eight ordinary frames after readback/assertions before collecting interval samples.
            if (++frame == WARM - 8) { warmPixels = pixels(); warmState = renderState(); capture("warm"); verifyScene(); }
            if (frame < WARM + MEASURE) return;
            String finalPixels = pixels();
            capture("final");
            check(warmPixels.equals(finalPixels), "Consumer pixels changed between endpoints: " + SCENES[scene] + " " + warmPixels + " != " + finalPixels + " inputBefore=" + warmState + " inputAfter=" + renderState());
            check(org.lwjgl.opengl.GL33C.glGetError() == org.lwjgl.opengl.GL33C.GL_NO_ERROR, "Consumer left a GL error");
            verifyScene();
            var result = new JsonObject(); result.addProperty("scene", SCENES[scene]); result.addProperty("pixelCrc32", finalPixels);
            result.addProperty("endpointPixelsEqual", true); result.addProperty("consumerAssertions", true); result.addProperty("fontScopeRestored", true);
            result.addProperty("renderInputs", renderState());
            if (scene == 0) result.add("terrainCrc32", terrain());
            for (int i = 0; i < samples.length; i++) result.add(METRICS[i], summary(samples[i]));
            results.add(result); System.out.println("RIVET_UI_CONSUMER_SCENE " + SCENES[scene]);
            Files.writeString(Path.of(System.getenv("RIVET_UI_BENCH_OUTPUT")).resolveSibling("partial-scenes.json"), new GsonBuilder().setPrettyPrinting().create().toJson(results));
            if (++scene < SCENES.length) { show(); return; }
            var report = new JsonObject(); report.addProperty("variant", System.getenv("RIVET_UI_CONSUMER_VARIANT"));
            report.addProperty("inputs", System.getenv("RIVET_UI_BENCH_INPUTS")); report.addProperty("fixtureInputs", System.getenv("RIVET_UI_CONSUMER_FIXTURE_INPUTS"));
            report.addProperty("warmFrames", WARM); report.addProperty("measuredFrames", MEASURE); report.addProperty("glyphPixelCrc", glyphPixels);
            report.addProperty("fixedUnderlay", true); report.addProperty("syntheticTabPlayers", 96); report.addProperty("syntheticMapMarkers", 4096);
            report.addProperty("actualTradeTransport", true); report.addProperty("tradeRows", 14);
            report.addProperty("directTerrainVerified", true);
            report.add("loadedClasses", loadedClasses);
            report.addProperty("tradeDatasetSha256", dev.abros.rivet.core.Hashes.sha256(dataset.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            report.add("scenes", results);
            Path output = Path.of(System.getenv("RIVET_UI_BENCH_OUTPUT")); Files.createDirectories(output.getParent());
            Files.writeString(output, new GsonBuilder().setPrettyPrinting().create().toJson(report));
            restore(); done = true; System.out.println("RIVET_UI_CONSUMER_OK scenes=" + SCENES.length); mc.stop();
        } catch (Throwable failure) { fail(failure); }
    }

    private static void show() throws Exception {
        var mc = Minecraft.getInstance(); target = null; rendering = false;
        switch (scene) {
            case 0 -> {
                var map = new WorldMapScreen(null); set(map, "markerDrawer", true); mc.setScreen(map); target = map; begin();
            }
            case 1 -> { mc.setScreen(null); command("cards"); phase = 4; }
            case 2 -> { mc.setScreen(null); command("review"); phase = 6; }
            case 3, 4 -> {
                if (mc.player.containerMenu instanceof TradeMenu) mc.player.closeContainer();
                setupTab(); RivetTab.reset(); if (scene == 4) RivetTab.scroll(-1);
                var screen = new TabConsumer(scene == 4); mc.setScreen(screen); target = screen; begin(); phase = 3;
            }
            default -> throw new IllegalStateException("Unknown consumer scene");
        }
        mouse();
    }
    private static void begin() { frame = 0; lastStart = 0; rendering = false; warmPixels = null; }
    private static void command(String scene) { Minecraft.getInstance().getConnection().sendCommand("uiConsumer " + scene); }
    private static JsonArray rows(TradeListScreen list) throws Exception { return (JsonArray) get(list, "rows"); }
    private static void checkCards(TradeListScreen list, boolean complete) throws Exception {
        var rows = rows(list); check(rows.size() == (complete ? 14 : 10), "Trade pagination changed");
        check(rows.get(0).getAsJsonObject().getAsJsonArray("give").get(0).getAsJsonObject().get("count").getAsInt() == 128, "Newest offer order changed");
        check(rows.get(1).getAsJsonObject().get("receiveCount").getAsInt() == 0, "Unpublished counteroffer became visible");
        var ids = new HashSet<String>(); for (var row : rows) check(ids.add(row.getAsJsonObject().get("id").getAsString()), "Duplicate paginated deal");
    }
    private static void setupMap() throws Exception {
        var mc = Minecraft.getInstance(); originalMarkers = get(WorldMapClient.class, "markers");
        // Only the displayed marker snapshot changes. Do not replace a repository under pending
        // owner-bound terrain reads; no marker edit/action is performed and flush saves only tiles.
        var markers = new ArrayList<MapMarker>(); var random = new Random(1847);
        for (int i = 0; i < 4096; i++) markers.add(new MapMarker(new UUID(0, i + 1), mc.level.dimension().location().toString(), "Место " + i + " — долина", mc.player.getBlockX() + random.nextInt(1024) - 512, mc.player.getBlockY(), mc.player.getBlockZ() + random.nextInt(1024) - 512, 0xffe1bf73, "pin"));
        set(WorldMapClient.class, "markers", List.copyOf(markers));
        MapRenderSettings.INSTANCE.radarWorld = false; MapSettings.INSTANCE.enabled = true;
    }
    private static void setupTab() {
        if (players.isEmpty()) for (int i = 0; i < 96; i++) players.add(new PlayerInfo(new com.mojang.authlib.GameProfile(UUID.nameUUIDFromBytes(("ui-consumer-tab-" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8)), "LongPlayerName" + i), false) {
            @Override public int getLatency() { return 10000; }
        });
        for (var player : players) {
            var data = new JsonObject(); data.addProperty("prefix", "<#9147FF>&l[Очень длинный префикс администратора]&r");
            data.addProperty("suffix", "<#1E90FF>&oОчень длинный суффикс игрока&r"); tabMetadata.put(player.getProfile().getId(), data);
        }
        SocialSettings.INSTANCE.grouping = 0; SocialSettings.INSTANCE.density = 1; SocialSettings.INSTANCE.heads = true;
        SocialSettings.INSTANCE.ping = true; SocialSettings.INSTANCE.tabOpacity = .94;
        stabilizeTab();
    }
    private static void stabilizeTab() {
        // Periodic live state packets may replace the outer state. Reapply only the synthetic TAB
        // dataset before timing; leave the real transport and rendering implementations intact.
        SocialClient.players.putAll(tabMetadata);
        ServerMenuClient.state.addProperty("restartAt", 0); ServerMenuClient.state.addProperty("maximum", 100);
        ServerMenuClient.state.addProperty("pinnedText", "Проверка общего списка — префиксы, суффиксы и точная задержка");
    }
    private static void verifyScene() throws Exception {
        var mc = Minecraft.getInstance();
        if (scene == 0) check(WorldMapClient.markers().size() == 4096 && target instanceof WorldMapScreen map && !map.visibleMarkers().isEmpty(), "World map fixture not consumed");
        else if (scene == 1) checkCards((TradeListScreen) target, true);
        else if (scene == 2) check(((TradeMenu) mc.player.containerMenu).changes.get(TradeMenu.STRIDE).after().getCount() == 3000, "Trade review changed while drawing");
        else {
            var viewport = RivetTab.rowsViewport; check(viewport != null && RivetTab.hits.size() > 20, "TAB actual renderer missing rows");
            var expected = players.stream().sorted(Comparator.comparing(p -> p.getProfile().getName().toLowerCase(Locale.ROOT))).skip(scene == 4 ? 3 : 0).limit(RivetTab.hits.size()).map(p -> p.getProfile().getId()).toList();
            check(RivetTab.hits.stream().map(RivetTab.Hit::player).toList().equals(expected), "TAB scrolling lost or repeated players");
            for (var hit : RivetTab.hits) check(hit.x() >= viewport.x() && hit.y() >= viewport.y() && hit.x() + hit.w() <= viewport.right() && hit.y() + hit.h() <= viewport.bottom(), "TAB clipping changed");
        }
    }
    private static void mouse() throws Exception {
        var mc = Minecraft.getInstance(); if (target == null) return;
        int x = 2, y = 2;
        if (scene == 2 && mc.player.containerMenu instanceof TradeMenu menu) {
            var slot = menu.getSlot(TradeMenu.STRIDE); x = (target.width - 256) / 2 + slot.x + 8; y = (target.height - 234) / 2 + slot.y + 8;
        }
        var move = net.minecraft.client.MouseHandler.class.getDeclaredMethod("onMove", long.class, double.class, double.class); move.setAccessible(true);
        move.invoke(mc.mouseHandler, mc.getWindow().getWindow(), x * (double) mc.getWindow().getScreenWidth() / target.width, y * (double) mc.getWindow().getScreenHeight() / target.height);
    }
    private static String pixels() {
        var target = Minecraft.getInstance().getMainRenderTarget(); var buffer = org.lwjgl.system.MemoryUtil.memAlloc(target.width * target.height * 4);
        try {
            org.lwjgl.opengl.GL33C.glReadPixels(0, 0, target.width, target.height, org.lwjgl.opengl.GL33C.GL_RGBA, org.lwjgl.opengl.GL33C.GL_UNSIGNED_BYTE, buffer);
            var crc = new java.util.zip.CRC32(); crc.update(buffer); return Long.toHexString(crc.getValue());
        } finally { org.lwjgl.system.MemoryUtil.memFree(buffer); }
    }
    private static String renderState() {
        if (scene < 3) return SCENES[scene];
        var row = new JsonObject();
        for (String key : List.of("maximum", "pinnedText", "restartAt")) row.add(key, ServerMenuClient.state.get(key));
        row.addProperty("syntheticMetadata", players.stream().filter(player -> SocialClient.players.containsKey(player.getProfile().getId())).count());
        return row.toString();
    }
    private static JsonObject terrain() {
        var rows = new TreeMap<String, String>();
        var json = new Gson();
        for (var key : WorldMapClient.ownKeys()) {
            if (!WorldMapClient.explored(key)) continue;
            var tile = WorldMapClient.ownSnapshot(key); if (tile == null) continue;
            var crc = new java.util.zip.CRC32();
            for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                for (int value : new int[]{tile.color(x,z), tile.height(x,z), tile.groundHeight(x,z), tile.overlay(x,z), tile.glowing(x,z)?1:0, tile.blockLight(x,z), tile.skyLight(x,z)})
                    for (int shift = 0; shift < 32; shift += 8) crc.update(value >>> shift & 255);
                crc.update((tile.biome(x,z) + json.toJson(tile.layers(x,z))).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            rows.put(key.dimension() + ":" + key.x() + "," + key.z(), Long.toHexString(crc.getValue()));
        }
        check(rows.size() >= 9, "Actual world map lacks sampled terrain");
        return new Gson().toJsonTree(rows).getAsJsonObject();
    }
    private static boolean mapReady() throws Exception {
        var mc = Minecraft.getInstance();
        if (mc.level.getLightEngine().hasLightWork() || get(WorldMapClient.class, "scanning") != null
                || !((Collection<?>) get(WorldMapClient.class, "loading")).isEmpty()
                || !((Collection<?>) get(MapTerrainCache.class, "pending")).isEmpty()
                || !((Collection<?>) get(MapRegionTextures.class, "pending")).isEmpty()
                || !((Map<?, ?>) get(MapRegionTextures.class, "prepared")).isEmpty()) return false;
        var sampled = ((Map<?, ?>) get(WorldMapClient.class, "scanned")).keySet();
        var layer = MapCaves.layer(mc.level.dimension().location().toString()); var center = mc.player.chunkPosition();
        var ready = WorldMapClient.class.getDeclaredMethod("sampleReady", net.minecraft.client.multiplayer.ClientLevel.class, int.class, int.class); ready.setAccessible(true);
        int radius = mc.options.getEffectiveRenderDistance(), count = 0;
        for (int z = -radius; z <= radius; z++) for (int x = -radius; x <= radius; x++) {
            int cx = center.x + x, cz = center.z + z;
            if (!(Boolean) ready.invoke(null, mc.level, cx, cz)) continue;
            count++; if (!sampled.contains(new WorldMapClient.TileKey(layer, cx, cz))) return false;
        }
        return count >= 9;
    }
    private static void verifyTerrain() throws Exception {
        var mc = Minecraft.getInstance(); var rows = new JsonObject(); boolean equal = true;
        for (var key : WorldMapClient.ownKeys()) {
            if (key.layer().cave() || !WorldMapClient.explored(key) || !mc.level.hasChunk(key.x(), key.z())) continue;
            var difference = differences(WorldMapClient.ownSnapshot(key), directSample(key));
            rows.add(key.x() + "," + key.z(), difference); equal &= difference.size() == 0;
        }
        Files.writeString(Path.of(System.getenv("RIVET_UI_BENCH_OUTPUT")).resolveSibling("terrain-proof.json"), new GsonBuilder().setPrettyPrinting().create().toJson(rows));
        check(equal && rows.size() >= 9, "Prepared map differs from the direct current-world sampler; inspect terrain-proof.json");
        System.out.println("RIVET_UI_CONSUMER_TERRAIN_VERIFIED tiles=" + rows.size());
    }
    private static MapTile directSample(WorldMapClient.TileKey key) {
        var mc = Minecraft.getInstance(); var result = new MapTile(); var chunk = mc.level.getChunk(key.x(), key.z());
        var at = new net.minecraft.core.BlockPos.MutableBlockPos();
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            var sample = MapSurfaceSampler.sample(mc.level, chunk, key.x()*16+x, key.z()*16+z, at); if (sample == null) continue;
            result.set(x,z,sample.base(),sample.top(),sample.ground(),sample.overlay(),sample.glowing(),sample.layers());
            result.biome(x,z,sample.biome()); result.blockLight(x,z,sample.blockLight()); result.skyLight(x,z,sample.skyLight());
        }
        return result;
    }
    private static JsonObject differences(MapTile before, MapTile after) {
        String[] names = {"color", "height", "groundHeight", "overlay", "glowing", "blockLight", "skyLight", "biome", "layers"};
        int[] counts = new int[names.length]; var json = new Gson();
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            Object[] a = column(before, x, z, json), b = column(after, x, z, json);
            for (int i = 0; i < names.length; i++) if (!Objects.equals(a[i], b[i])) counts[i]++;
        }
        var result = new JsonObject(); for (int i = 0; i < names.length; i++) if (counts[i] > 0) result.addProperty(names[i], counts[i]); return result;
    }
    private static Object[] column(MapTile tile, int x, int z, Gson json) {
        return new Object[]{tile.color(x,z), tile.height(x,z), tile.groundHeight(x,z), tile.overlay(x,z), tile.glowing(x,z), tile.blockLight(x,z), tile.skyLight(x,z), tile.biome(x,z), json.toJson(tile.layers(x,z))};
    }
    private static void capture(String endpoint) {
        if (!"true".equals(System.getenv("RIVET_UI_CONSUMER_CAPTURE"))) return;
        var mc = Minecraft.getInstance(); net.minecraft.client.Screenshot.grab(mc.gameDirectory, SCENES[scene] + "-" + endpoint + ".png", mc.getMainRenderTarget(), ignored -> {});
    }
    private static void verifyLoadedClasses() throws Exception {
        var expected = JsonParser.parseString(System.getenv("RIVET_UI_CONSUMER_CLASSES")).getAsJsonObject();
        check(expected.size() == 7, "Loaded-class proof is incomplete");
        for (var entry : expected.entrySet()) {
            var type = Class.forName(entry.getKey(), false, UiConsumerHarness.class.getClassLoader());
            try (var input = type.getResourceAsStream("/" + entry.getKey().replace('.', '/') + ".class")) {
                check(input != null, "Cannot inspect selected consumer class");
                String digest = dev.abros.rivet.core.Hashes.sha256(input.readAllBytes());
                check(digest.equals(entry.getValue().getAsString()), "Loaded consumer class differs from selected artifact: " + entry.getKey());
                loadedClasses.addProperty(entry.getKey(), digest);
            }
        }
    }
    private static JsonObject summary(long[] values) {
        long[] sorted = values.clone(); Arrays.sort(sorted); long sum = 0; for (long value : sorted) sum += value;
        var result = new JsonObject(); result.addProperty("mean", sum / (double) sorted.length); result.addProperty("p50", sorted[sorted.length / 2]);
        result.addProperty("p95", sorted[(int) (sorted.length * .95)]); result.addProperty("p99", sorted[(int) (sorted.length * .99)]); result.addProperty("max", sorted[sorted.length - 1]); return result;
    }
    private static Object get(Object owner, String name) throws Exception {
        var field = (owner instanceof Class<?> type ? type : owner.getClass()).getDeclaredField(name); field.setAccessible(true); return field.get(owner instanceof Class<?> ? null : owner);
    }
    private static void set(Object owner, String name, Object value) throws Exception {
        var field = (owner instanceof Class<?> type ? type : owner.getClass()).getDeclaredField(name); field.setAccessible(true); field.set(owner instanceof Class<?> ? null : owner, value);
    }
    private static void restore() throws Exception {
        if (originalMarkers != null) set(WorldMapClient.class, "markers", originalMarkers);
        for (var player : players) SocialClient.players.remove(player.getProfile().getId());
    }
    private static void fail(Throwable failure) {
        done = true; System.out.println("RIVET_UI_CONSUMER_FAILED"); failure.printStackTrace();
        try { restore(); } catch (Exception suppressed) { failure.addSuppressed(suppressed); }
        Minecraft.getInstance().stop();
    }
    private static void check(boolean value, String message) { if (!value) throw new IllegalStateException(message); }
    private static final class TabConsumer extends Screen implements RivetUiScreen {
        private final boolean hovered;
        TabConsumer(boolean hovered) { super(Component.literal("TAB consumer fixture")); this.hovered = hovered; }
        @Override public void render(GuiGraphics graphics, int mouseX, int mouseY, float partial) {
            var hit = RivetTab.hits.isEmpty() ? null : RivetTab.hits.getFirst();
            RivetTab.draw(graphics, hovered && hit != null ? hit.x() + 8 : -1, hovered && hit != null ? hit.y() + 8 : -1, players);
        }
    }
    private UiConsumerHarness() {}
}
