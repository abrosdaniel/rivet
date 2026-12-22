package dev.abros.rivet.client;

import com.google.gson.*;
import com.mojang.blaze3d.platform.NativeImage;
import dev.abros.rivet.core.map.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;

/** Fixture-only simultaneous real sampling, prepared GPU uploads and radar portrait consumers. */
final class MapMixedWork {
    static final String POLICY = System.getenv("RIVET_MAP_FRAME_POLICY");
    private static final List<MapRegionTextures.Key> regions = new ArrayList<>();
    private static final Map<WorldMapClient.TileKey, MapTile> terrain = new LinkedHashMap<>();
    private static final Gson JSON = new Gson();
    private static final Map<MapWorkBudget.Kind, List<Long>> work = new EnumMap<>(MapWorkBudget.Kind.class);
    private static final long[] admitted = new long[3], deferred = new long[3];
    private static final List<Long> totals = new ArrayList<>();
    private static int sampleFrame, uploadFrame, portraitFrame, completeFrame;
    private static long tickSampleWork;
    private static Long tickLedgerStarted;
    private static int accountedTicks;
    private static WorldMapClient.TileKey partialKey;
    private static MapTile partialExpected;

    static void initialize() throws Exception {
        if (!Set.of("accounting", "shared").contains(POLICY)) throw new IllegalStateException("Unknown fixture frame policy");
        MapFrameWork.frame = new MapWorkBudget.Frame(POLICY.equals("shared"));
        var mc = Minecraft.getInstance();var center = mc.player.chunkPosition();
        var layer = MapCaves.layer(mc.level.dimension().location().toString());
        var scanned = (Map<?, ?>)field(WorldMapClient.class, "scanned");
        for (int z = -1; z <= 1; z++) for (int x = -1; x <= 1; x++) {
            var key = new WorldMapClient.TileKey(layer, center.x + x, center.z + z);
            check(scanned.containsKey(key), "Mixed fixture needs nine fully sampled loaded baseline tiles");
            var cached = WorldMapClient.tile(key.layer(), key.x(), key.z()).copy();
            var current = directSample(key, cached);
            if (!tileHash(cached).equals(tileHash(current))) difference("INITIAL", key, cached, current);
            // Expected pixels come from today's actual world, not a possibly stale startup cache.
            terrain.put(key, current);
        }
        checkHaloInvalidation();
    }

    static void checkProfilingDisabled() {
        check(MapFrameWork.frame==null&&MapFrameWork.start()==0,"Normal map path retained a profiling ledger or timing sample");
        for(var kind:MapWorkBudget.Kind.values())check(MapFrameWork.admit(kind),"Normal map path applied an experimental shared cap");
    }

    static void begin() throws Exception {
        MapRegionTextures.reset();Minimap.reset();regions.clear();
        totals.clear();work.clear();Arrays.fill(admitted, 0);Arrays.fill(deferred, 0);
        for (var kind : MapWorkBudget.Kind.values()) work.put(kind, new ArrayList<>());
        sampleFrame = uploadFrame = portraitFrame = completeFrame = 0;
        tickSampleWork = 0;tickLedgerStarted = null;accountedTicks = 0;
        // Independent prepared pages have no source terrain or disk preview work to confound uploads.
        var pending = (Map<Object, Object>)field(MapRegionTextures.class, "prepared");
        var type = Class.forName(MapRegionTextures.class.getName() + "$Prepared");
        var constructor = type.getDeclaredConstructors()[0];constructor.setAccessible(true);
        for (int i = 0; i < 24; i++) {
            var key = new MapRegionTextures.Key("rivet:mixed-frame-fixture", i, 0, 0);
            var memory = MapDerivedMemory.reserve(key, 16384, 16384);check(memory != null, "Missing fixture page lease");
            pending.put(key, constructor.newInstance(image(64, i), 0, (long)i, false, MapTerrainCache.styleEpoch(), memory));
            regions.add(key);
        }
        var areaType = Class.forName(Minimap.class.getName() + "$Area");
        var areaConstructor = areaType.getDeclaredConstructors()[0];areaConstructor.setAccessible(true);
        var area = areaConstructor.newInstance(0, 0, 512, 1, "rivet:mixed-frame-fixture", MapLayer.SURFACE);
        var readyType = Class.forName(Minimap.class.getName() + "$Prepared");
        var readyConstructor = readyType.getDeclaredConstructors()[0];readyConstructor.setAccessible(true);
        var memory = MapDerivedMemory.reserve(null, 512L * 512 * 4, 512L * 512 * 4);
        check(memory != null, "Missing fixture minimap lease");
        set(Minimap.class, "textureDimension", "rivet:mixed-frame-fixture");set(Minimap.class, "textureBand", MapLayer.SURFACE);
        set(Minimap.class, "prepared", readyConstructor.newInstance(image(512, 24), memory, area, 24L,
                field(Minimap.class, "generation"), MapTerrainCache.styleEpoch(), UiKit.surface()));
        WorldMapClient.resample();
    }

    static void drawUploads() throws Exception {
        var upload = Minimap.class.getDeclaredMethod("uploadPrepared");upload.setAccessible(true);upload.invoke(null);
        // compose=false uses the ordinary prepared-page consumption and upload admission path.
        var resolve = MapRegionTextures.class.getDeclaredMethod("texture", MapRegionTextures.Key.class, int.class, boolean.class);
        resolve.setAccessible(true);
        for (var key : regions) resolve.invoke(null, key, 0, false);
    }

    static void afterDraw(int frame, boolean portraitsReady) throws Exception {
        var ledger = MapFrameWork.frame;totals.add(ledger.spent());
        check(tickLedgerStarted == null || tickLedgerStarted.equals(field(MapFrameWork.class, "previous")), "Frame boundary discarded client tick accounting");
        check(ledger.spent(MapWorkBudget.Kind.SAMPLE) >= tickSampleWork, "Pre discarded sampling work already charged by client ticks");
        tickSampleWork = 0;tickLedgerStarted = null;
        for (var kind : MapWorkBudget.Kind.values()) {
            work.get(kind).add(ledger.spent(kind));admitted[kind.ordinal()] += ledger.admitted(kind);deferred[kind.ordinal()] += ledger.deferred(kind);
        }
        var sampled = ((Map<?, ?>)field(WorldMapClient.class, "scanned")).keySet();
        if (sampleFrame == 0 && sampled.containsAll(terrain.keySet()) && sampled.contains(partialKey)) sampleFrame = frame;
        if (uploadFrame == 0 && field(Minimap.class, "prepared") == null && ((Map<?, ?>)field(MapRegionTextures.class, "prepared")).isEmpty()) uploadFrame = frame;
        if (portraitFrame == 0 && portraitsReady) portraitFrame = frame;
        if (completeFrame == 0 && sampleFrame > 0 && uploadFrame > 0 && portraitFrame > 0) completeFrame = frame;
    }

    static JsonObject capture() throws Exception {
        check(completeFrame > 0, "Mixed work did not converge within the fixture wave");
        var hashes = new JsonObject();
        for (var entry : terrain.entrySet()) {
            var key = entry.getKey();var current = WorldMapClient.tile(key.layer(), key.x(), key.z());
            var expectedHash = tileHash(entry.getValue());var actualHash = tileHash(current);
            if (!expectedHash.equals(actualHash)) difference("RESAMPLED", key, entry.getValue(), current);
            check(expectedHash.equals(actualHash), "Deferred sampling changed terrain pixels or metadata");
            check(WorldMapClient.explored(entry.getKey()), "Deferred sampling lost exploration");
            hashes.addProperty(entry.getKey().x() + "," + entry.getKey().z(), expectedHash);
        }
        var textures = (Map<MapRegionTextures.Key, MapRegionTextures.Texture>)field(MapRegionTextures.class, "textures");
        for (int i = 0; i < regions.size(); i++) {
            var texture = textures.get(regions.get(i));check(texture != null, "Deferred page was lost");verifyPixels(texture.texture().getPixels(), i);
        }
        var minimap = (DynamicTexture)field(Minimap.class, "texture");check(minimap != null, "Deferred minimap was lost");verifyPixels(minimap.getPixels(), 24);
        var result = new JsonObject();result.addProperty("policy", POLICY);result.addProperty("terrainTiles", terrain.size());
        result.addProperty("regionUploads", regions.size());result.addProperty("minimapUploads", 1);
        result.addProperty("sampleConvergenceFrame", sampleFrame);result.addProperty("uploadConvergenceFrame", uploadFrame);
        result.addProperty("portraitConvergenceFrame", portraitFrame);result.addProperty("allConvergenceFrame", completeFrame);
        result.addProperty("uninterruptibleUnitsIncluded", true);result.add("terrainCrc32", hashes);result.add("actualWork", SkinPerformanceHarness.stats(totals));
        check(accountedTicks > 0, "Mixed fixture never observed a client tick");result.addProperty("tickChargesPreserved", true);result.addProperty("accountedTicks", accountedTicks);
        check(tileHash(partialExpected).equals(tileHash(WorldMapClient.tile(partialKey.layer(),partialKey.x(),partialKey.z()))), "Cancelled partial scan lost or mixed terrain columns");
        result.addProperty("neighborBiomeInvalidation", true);result.addProperty("partialScanRestarted", true);
        var stages = new JsonObject();for (var kind : MapWorkBudget.Kind.values()) {
            var stage = SkinPerformanceHarness.stats(work.get(kind));stage.addProperty("admitted", admitted[kind.ordinal()]);stage.addProperty("deferred", deferred[kind.ordinal()]);stages.add(kind.name(), stage);
        }result.add("stageWork", stages);
        MapRegionTextures.reset();Minimap.reset();
        // Portrait leases remain owned by the radar cache until its next clear; compare uploads separately.
        result.addProperty("uploadedPixelsPreserved", true);result.addProperty("explorationPreserved", true);
        return result;
    }

    static void afterTick() throws Exception { tickSampleWork = MapFrameWork.frame.spent(MapWorkBudget.Kind.SAMPLE);tickLedgerStarted = (Long)field(MapFrameWork.class, "previous");accountedTicks++; }

    private static void checkHaloInvalidation() throws Exception {
        var mc=Minecraft.getInstance();var center=mc.player.chunkPosition();var layer=MapCaves.layer(mc.level.dimension().location().toString());
        var key=new WorldMapClient.TileKey(layer,center.x,center.z);
        var cached=WorldMapClient.tile(layer,key.x(),key.z()).copy();
        cached.set(0,0,cached.color(0,0)^0x00010101,cached.height(0,0),cached.groundHeight(0,0),cached.overlay(0,0),cached.glowing(0,0),cached.layers(0,0));
        cached.biome(0,0,"rivet:stale-neighbor-fixture");
        ((Map<WorldMapClient.TileKey,MapTile>)field(WorldMapClient.class,"tiles")).put(key,cached);
        var scanned=(Map<?,?>)field(WorldMapClient.class,"scanned");
        check(scanned.containsKey(key),"Fixture must start with an already sampled neighbor");
        WorldMapClient.chunkLoaded(mc.level,new net.minecraft.world.level.ChunkPos(center.x+1,center.z+1));
        check(!scanned.containsKey(key),"Neighbor chunk load retained stale biome/tint sample");
        var explore=WorldMapClient.class.getDeclaredMethod("explore");explore.setAccessible(true);
        for(int i=0;i<128&&field(WorldMapClient.class,"scanning")==null;i++)explore.invoke(null);
        partialKey=(WorldMapClient.TileKey)field(WorldMapClient.class,"scanning");
        int cursor=(int)field(WorldMapClient.class,"scanPixel");check(partialKey!=null&&cursor>0&&cursor<256,"Fixture did not reach a real partial surface scan");
        partialExpected=directSample(partialKey,WorldMapClient.tile(partialKey.layer(),partialKey.x(),partialKey.z()));
        WorldMapClient.chunkLoaded(mc.level,new net.minecraft.world.level.ChunkPos(partialKey.x()+1,partialKey.z()+1));
        check(field(WorldMapClient.class,"scanning")==null&&(int)field(WorldMapClient.class,"scanPixel")==0&&!scanned.containsKey(partialKey),"Neighbor chunk load retained a partial stale scan");
        check(((Set<?>)field(WorldMapClient.class,"changedChunks")).contains(partialKey),"Cancelled partial scan lost its pending update outside discovery offsets");
    }

    private static MapTile directSample(WorldMapClient.TileKey key, MapTile previous) {
        var mc=Minecraft.getInstance();var result=previous.copy();var chunk=mc.level.getChunk(key.x(),key.z());
        var at=new net.minecraft.core.BlockPos.MutableBlockPos();
        check(!key.layer().cave(), "Mixed benchmark expects surface terrain");
        for(int z=0;z<16;z++)for(int x=0;x<16;x++){
            var sample=MapSurfaceSampler.sample(mc.level,chunk,key.x()*16+x,key.z()*16+z,at);
            if(sample==null){result.set(x,z,0,0);continue;}
            result.set(x,z,sample.base(),sample.top(),sample.ground(),sample.overlay(),sample.glowing(),sample.layers());
            result.biome(x,z,sample.biome());result.blockLight(x,z,sample.blockLight());result.skyLight(x,z,sample.skyLight());
        }return result;
    }
    private static void difference(String phase,WorldMapClient.TileKey key,MapTile expected,MapTile actual){
        var categories=new TreeMap<String,Integer>();int firstX=-1,firstZ=-1;
        for(int z=0;z<16;z++)for(int x=0;x<16;x++){
            var before=column(expected,x,z);var after=column(actual,x,z);
            for(var name:before.keySet())if(!Objects.equals(before.get(name),after.get(name))){categories.merge(name,1,Integer::sum);if(firstX<0){firstX=x;firstZ=z;}}
        }
        System.out.println("RIVET_MAP_TERRAIN_"+phase+"_DIFFERENCE tile="+key.x()+","+key.z()+" firstColumn="+firstX+","+firstZ+" categories="+JSON.toJson(categories));
    }

    private static String tileHash(MapTile tile) {
        check(tile != null, "Missing sampled tile");
        var crc = new java.util.zip.CRC32();
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            for (int value : new int[]{tile.color(x,z), tile.height(x,z), tile.groundHeight(x,z), tile.overlay(x,z), tile.glowing(x,z)?1:0, tile.blockLight(x,z), tile.skyLight(x,z)})
                for (int shift = 0; shift < 32; shift += 8) crc.update(value >>> shift & 255);
            crc.update((tile.biome(x,z) + JSON.toJson(tile.layers(x,z))).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }return Long.toHexString(crc.getValue());
    }
    private static Map<String, Object> column(MapTile tile, int x, int z) {
        var values = new TreeMap<String, Object>();values.put("color", tile.color(x,z));values.put("height", tile.height(x,z));
        values.put("groundHeight", tile.groundHeight(x,z));values.put("overlay", tile.overlay(x,z));values.put("glowing", tile.glowing(x,z));
        values.put("blockLight", tile.blockLight(x,z));values.put("skyLight", tile.skyLight(x,z));values.put("biome", tile.biome(x,z));
        values.put("layers", tile.layers(x,z));return values;
    }
    private static int pixel(int x, int y, int seed) { return 0xff000000 | (x * 31 + seed * 19 & 255) << 16 | (y * 17 + seed * 13 & 255) << 8 | (x + y + seed & 255); }
    private static NativeImage image(int side, int seed) { var image = new NativeImage(side, side, false);for (int y=0;y<side;y++) for(int x=0;x<side;x++) image.setPixelRGBA(x,y,pixel(x,y,seed));return image; }
    private static void verifyPixels(NativeImage image, int seed) { for(int y=0;y<image.getHeight();y++) for(int x=0;x<image.getWidth();x++) check(image.getPixelRGBA(x,y)==pixel(x,y,seed), "Prepared GPU pixels changed"); }
    private static Object field(Class<?> type, String name) throws Exception { var field=type.getDeclaredField(name);field.setAccessible(true);return field.get(null); }
    private static void set(Class<?> type, String name, Object value) throws Exception { var field=type.getDeclaredField(name);field.setAccessible(true);field.set(null,value); }
    private static void check(boolean value, String message) { if(!value) throw new IllegalStateException(message); }
    private MapMixedWork() {}
}
