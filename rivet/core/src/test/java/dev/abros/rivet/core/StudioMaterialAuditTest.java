package dev.abros.rivet.core;

import java.nio.file.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StudioMaterialAuditTest {
    @Test void validatePackOrDirectory()throws Exception{
        var input=Path.of(System.getProperty("studioMaterial","../../docs/server/examples/eclipse"));
        if(Files.isDirectory(input)){
            var report=StudioPackage.inspectSource(Files.readAllBytes(input.resolve("material.json")),
                Files.readAllBytes(input.resolve("effect.rfx")));
            assertTrue(report.unused().isEmpty(),()->input+": use in effect.rfx return value or remove "+report.unused());
        }else{
            var report=StudioPack.inspect(input);
            assertTrue(report.warnings().isEmpty(),()->input+": use in effect.rfx return value or remove "+report.warnings());
        }
    }
}
