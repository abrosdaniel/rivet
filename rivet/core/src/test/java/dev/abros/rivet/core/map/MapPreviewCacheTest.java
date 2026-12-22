package dev.abros.rivet.core.map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class MapPreviewCacheTest {
 @TempDir Path root;
 @Test void survivesNewRepositoryAndSeparatesWorldPlayerLayerAndScale()throws Exception{
  UUID world=UUID.randomUUID(),player=UUID.randomUUID();var repo=new MapRepository(root,world,player);var layer=MapLayer.surface("minecraft:overworld");int[] pixels=new int[4096];Arrays.fill(pixels,0xff123456);
  repo.previews().write(layer,-1,2,3,pixels);var reopened=new MapRepository(root,world,player);
  assertArrayEquals(pixels,reopened.previews().read(layer,-1,2,3).orElseThrow());
  assertTrue(reopened.previews().read(layer,-1,2,2).isEmpty());
  assertTrue(reopened.previews().read(MapLayer.cave(layer.dimension(),32),-1,2,3).isEmpty());
  assertTrue(new MapRepository(root,UUID.randomUUID(),player).previews().read(layer,-1,2,3).isEmpty());
  assertTrue(new MapRepository(root,world,UUID.randomUUID()).previews().read(layer,-1,2,3).isEmpty());
  assertTrue(reopened.chunks(layer).isEmpty(),"Previews must never discover terrain");
 }
 @Test void overviewSurvivesRestartAndPreservesNeighbourQuadrants()throws Exception{
  var layer=MapLayer.surface("minecraft:overworld");var cache=new MapPreviewCache(root);
  int[] red=new int[4096],blue=new int[4096];Arrays.fill(red,0xff0000ff);Arrays.fill(blue,0xffff0000);
  cache.writePyramid(layer,-2,-2,0,red);cache.writePyramid(layer,-1,-2,0,blue);
  var reopened=new MapPreviewCache(root);var parent=reopened.read(layer,-1,-1,1).orElseThrow();
  assertEquals(red[0],parent[0]);assertEquals(blue[0],parent[32]);assertEquals(0,parent[32*64]);
  assertTrue(reopened.read(layer,-1,-1,4).isPresent());
  cache.writePyramid(layer,-2,-2,0,new int[4096]);parent=reopened.read(layer,-1,-1,1).orElseThrow();
  assertEquals(0,parent[0]);assertEquals(blue[0],parent[32]);
 }
 @Test void fineUpdateCannotEraseAnOverviewWhenIntermediateLevelsAreMissing()throws Exception{
  var layer=MapLayer.surface("minecraft:overworld");
  var cache=new MapPreviewCache(root);
  int[] overview=new int[4096],patch=new int[4096];
  Arrays.fill(overview,0xff4a8168);Arrays.fill(patch,0xff1199ee);
  cache.writePyramid(layer,0,1,3,overview);
  // No pages at levels 1 and 2. Only the first 8x8 overview pixels belong to this edit.
  cache.writePyramid(layer,0,8,0,patch);
  var reopened=new MapPreviewCache(root);
  for(int level=3;level<=4;level++){
   var pixels=reopened.read(layer,0,level==3?1:0,level).orElseThrow();
   int size=level==3?64:32,top=64-size;
   for(int z=0;z<size;z++)for(int x=0;x<size;x++)
    assertEquals(x<size/8&&z<size/8?patch[0]:overview[0],pixels[(z+top)*64+x],"level "+level+" at "+x+","+z);
  }
  cache.writePyramid(layer,-1,-1,3,overview);
  cache.writePyramid(layer,-1,-1,0,new int[4096]);
  var pixels=reopened.read(layer,-1,-1,3).orElseThrow();
  assertEquals(0,pixels[4095]);assertEquals(overview[0],pixels[63*64+55]);
 }
 @Test void corruptedAndTruncatedPreviewsAreIgnored()throws Exception{
  var cache=new MapPreviewCache(root);var layer=MapLayer.surface("minecraft:overworld");cache.write(layer,0,0,0,new int[4096]);Path file;try(var paths=Files.list(root.resolve("previews-v1"))){file=paths.findFirst().orElseThrow();}
  byte[] bytes=Files.readAllBytes(file);bytes[10]^=1;Files.write(file,bytes);assertTrue(cache.read(layer,0,0,0).isEmpty());
  Files.write(file,new byte[8]);assertTrue(cache.read(layer,0,0,0).isEmpty());
 }
 @Test void oldPreviewsAreBoundedWithoutDeletingTiles()throws Exception{
  var cache=new MapPreviewCache(root);var layer=MapLayer.surface("minecraft:overworld");Files.writeString(root.resolve("kept.tile"),"terrain");
  for(int x=0;x<2081;x++)cache.write(layer,x,0,0,new int[4096]);
  try(var files=Files.list(root.resolve("previews-v1"))){assertEquals(2048,files.count());}
  assertEquals("terrain",Files.readString(root.resolve("kept.tile")));
 }
}
