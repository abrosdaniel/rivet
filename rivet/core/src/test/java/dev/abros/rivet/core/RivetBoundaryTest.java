package dev.abros.rivet.core;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import static org.junit.jupiter.api.Assertions.*;

class RivetBoundaryTest {
 @Test void jsonArraysRespectTheirDeclaredLimit()throws Exception{
  String body="{\"data\":["+"0,".repeat(19999)+"0";
  assertEquals(20000,Json.parse(body+"]}").getAsJsonArray("data").size());
  assertThrows(IOException.class,()->Json.parse(body+",0]}"));
 }
 @Test void emptyStudioTransferRoundTrips()throws Exception{
  var parts=StudioTransfer.split("");
  assertEquals("",new StudioTransfer().accept(0,true,parts.getFirst()));
 }
}
