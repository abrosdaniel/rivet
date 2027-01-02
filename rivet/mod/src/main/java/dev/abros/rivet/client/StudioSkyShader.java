package dev.abros.rivet.client;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import net.minecraft.client.renderer.MultiBufferSource;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.abros.rivet.core.*;
import java.util.*;
import java.io.ByteArrayInputStream;
import static java.nio.charset.StandardCharsets.UTF_8;
import net.minecraft.client.Minecraft;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceProvider;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.DynamicTexture;
import java.io.IOException;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import org.joml.Matrix4f;

/** One depth-tested quad per effect. Flush each clip before changing its program or uniforms. */
final class StudioSkyShader {
    // Renderers can retain a layer while another clip or thumbnail is submitted.
    // Bind its program for the entire lifetime of the material, including deferred batches.
    private static RenderType layer(ResourceLocation id,ShaderInstance shader){
        return RenderType.create(id.getPath(),DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP,
        VertexFormat.Mode.QUADS,4096,false,false,RenderType.CompositeState.builder()
            .setShaderState(new RenderStateShard.ShaderStateShard(()->shader))
            .setTransparencyState(RenderStateShard.TRANSLUCENT_TRANSPARENCY)
            .setDepthTestState(RenderStateShard.LEQUAL_DEPTH_TEST)
            .setCullState(RenderStateShard.NO_CULL)
            .setWriteMaskState(RenderStateShard.COLOR_WRITE)
            .createCompositeState(false));
    }

    record Video(StudioMovie movie,StudioPackage pack){}
    private record Loaded(StudioPackage pack,StudioPackage.Definition inspector,ShaderInstance instance,RenderType layer,DynamicTexture texture,StudioMovieFrames frames){
        void close(){
            if(frames!=null)frames.close();
            instance.close();
            if(texture!=null)texture.close();
        }
    }
    private static final Map<StudioEffect.Type,Loaded> defaults=new EnumMap<>(StudioEffect.Type.class);
    private static final Map<StudioAsset,Loaded> external=new LinkedHashMap<>();
    static void sweep(){
        StudioFilm.sweep();
        for(var item:external.values())if(item.frames!=null)item.frames.sweep();
    }
    static void reset(){
        StudioFilm.reset();
        external.values().forEach(Loaded::close);
        external.clear();
    }
    static void register(RegisterShadersEvent event){
        StudioFilm.register(event);
        var restore=List.copyOf(external.values());
        reset();defaults.clear();
        for(var type:List.of(StudioEffect.Type.RIFT,StudioEffect.Type.PULSE,StudioEffect.Type.AURORA)){
            try{
                var pack=StudioPackage.bundled(type.name().toLowerCase(Locale.ROOT));
                var loaded=compile(pack,event.getResourceProvider(),"default_",null);
                event.registerShader(loaded.instance(),instance->defaults.put(type,loaded));
            }catch(Exception error){
                com.mojang.logging.LogUtils.getLogger().warn("Studio default unavailable "+type,error);
            }
        }
        for(var old:restore)install(old.pack,Set.of(),old.frames==null?null:old.frames.movie);
    }
    private static Loaded compile(StudioPackage pack,ResourceProvider provider,String prefix,StudioMovie movie)throws IOException{
        var id=ResourceLocation.fromNamespaceAndPath("rivet","studio_"+prefix+pack.data().asset().hash());
        ResourceProvider generated=location->{
            String path=location.getPath();
            if(!path.startsWith("shaders/core/"+id.getPath()+"."))return provider.getResource(location);
            String suffix=path.substring(path.lastIndexOf('.'));
            var base=provider.getResource(ResourceLocation.fromNamespaceAndPath("rivet","shaders/core/studio_sky"+suffix)).orElseThrow();
            return Optional.of(new Resource(base.source(),()->{
                String src;
                try(var stream=base.open()){src=new String(stream.readAllBytes(),UTF_8);}
                if(suffix.equals(".fsh"))src=src.replace("// RFX",pack.program());
                if(suffix.equals(".json")){
                    var json=Json.parse(src);
                    json.addProperty("vertex",id.toString());json.addProperty("fragment",id.toString());
                    if(pack.pixels()!=null)json.getAsJsonArray("samplers").add(Json.GSON.toJsonTree(Map.of("name","MaterialTexture")));
                    int i=0;
                    for(var p:pack.definition().parameters()){
                        if(p.equals(pack.facing()) || pack.unused().contains(p.id())){i++;continue;}
                        int size=p.type().equals("color")?3:1;
                        json.getAsJsonArray("uniforms").add(Json.GSON.toJsonTree(Map.of("name","u"+i++,"type","float","count",size,"values",List.of(0.0))));
                    }
                    src=json.toString();
                }
                return new ByteArrayInputStream(src.getBytes(UTF_8));
            }));
        };
        var instance=new ShaderInstance(generated,id,DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP);
        DynamicTexture texture=null;
        if(movie==null && pack.pixels()!=null){
            int w=(int)Math.sqrt(pack.pixels().length);
            var image=new NativeImage(w,w,false);
            for(int i=0;i<pack.pixels().length;i++){
                int c=pack.pixels()[i];
                image.setPixelRGBA(i%w,i/w,(c&0xff00ff00)|((c>>16)&255)|((c&255)<<16));
            }
            texture=new DynamicTexture(image);
            texture.setFilter(true,false);
            instance.setSampler("MaterialTexture",texture.getId());
        }
        return new Loaded(pack,pack.inspector(false),instance,layer(id,instance),texture,movie==null?null:new StudioMovieFrames(movie));
    }
    static boolean ready(StudioAsset file){return external.containsKey(file);}
    static int frame(StudioAsset file){return external.get(file).frames.frame();}
    static StudioMovie movie(StudioAsset file){
        var loaded=external.get(file);
        return loaded==null || loaded.frames==null?null:loaded.frames.movie;
    }
    static StudioMovie audio(StudioAsset file){
        var loaded=external.get(file);
        return loaded==null || loaded.frames==null?null:!loaded.frames.movie.audio?null:loaded.frames.movie;
    }
    static void install(StudioPackage pack,Set<StudioAsset> pinned){install(pack,pinned,null);}
    static void install(StudioPackage pack,Set<StudioAsset> pinned,StudioMovie movie){
        var file=pack.data().asset();
        if(ready(file))return;
        long bytes=external.values().stream().mapToLong(l->l.pack.data().asset().memoryBytes()).sum()+file.memoryBytes();
        while(external.size()>=StudioAsset.MAX_FILES || bytes>StudioAsset.TOTAL_BYTES){

            var old=external.keySet().stream().filter(key->!pinned.contains(key)).findFirst().orElseThrow();
            bytes-=old.memoryBytes();external.remove(old).close();
        }
        try{
            external.put(file,compile(pack,Minecraft.getInstance().getResourceManager(),"server_",movie));
        }catch(IOException error){throw new IllegalArgumentException(error);}
    }
    private static Loaded resolve(StudioEffect fx){
        if(fx==null || fx.shape()!=null || fx.model() || fx.type().screenOnly())return null;
        return fx.type()==StudioEffect.Type.PACKAGE?external.get(fx.binding().file()):defaults.get(fx.type());
    }
    static final Map<StudioAsset,StudioPackage.Definition> models=new HashMap<>();
    static StudioPackage.Definition definition(StudioEffect fx){
        if(fx!=null && fx.model())return models.get(fx.binding().file());
        if(fx!=null && fx.type().screenOnly())return StudioOptics.spec(fx.type()).definition();
        var loaded=resolve(fx);
        return loaded==null?null:loaded.inspector;
    }
    static StudioPackage.Parameter facing(StudioEffect fx){
        var loaded=resolve(fx);
        return loaded==null || fx.anchor()==null?null:loaded.pack.facing();
    }
    static boolean follows(StudioEffect fx,int ms){
        var control=facing(fx);
        return control!=null && (fx.binding()==null?control.value():fx.binding().value(control,ms))==1;
    }
    static List<String> unused(StudioEffect fx){
        var loaded=resolve(fx);
        return loaded==null?List.of():loaded.pack.unused();
    }
    static boolean supports(StudioEffect.Sample sample){
        return sample.effect().shape()==null && resolve(sample.effect())!=null;
    }
    static void draw(Matrix4f matrix,MultiBufferSource.BufferSource buffers,StudioEffect.Sample sample,float x,float y,float radius){
        var layer=emit(matrix,buffers,sample,x,y,radius);
        // Uniforms and movie frames are per clip, even for two instances of the same material.
        if(layer!=null)buffers.endBatch(layer);
    }
    static RenderType emit(Matrix4f matrix,MultiBufferSource buffers,StudioEffect.Sample sample,float x,float y,float radius){
        int color=Math.round(255*sample.strength())<<24 | sample.color();
        // UV2 is two signed shorts. Carry milliseconds and whole seconds without float precision loss.
        int elapsed=sample.elapsed();
        var loaded=resolve(sample.effect());
        if(loaded==null || loaded.frames!=null && !loaded.frames.select(loaded.instance,sample))return null;
        var shader=loaded.instance();
        var mesh=buffers.getBuffer(loaded.layer());
        int i=0;
        for(var p:loaded.pack.definition().parameters()){
            if(p.equals(loaded.pack.facing()) || loaded.pack.unused().contains(p.id())){i++;continue;}
            var binding=sample.effect().binding();
            double value=binding==null?p.value():binding.value(p,sample.elapsed());
            // Only Rivet's three built-ins use this time convention. Parameter keys
            // and uploaded RFX programs keep the author's original local clock.
            if(sample.period()>0 && sample.effect().type()!=StudioEffect.Type.PACKAGE && p.id().equals("speed") &&
                (binding==null || binding.keys().stream().noneMatch(key->key.id().equals("speed")))){
                elapsed=(int)Math.round(sample.shaderSeconds(value)*1000);
                value=1;
            }
            var u=shader.safeGetUniform("u"+i++);
            if(p.type().equals("color")){
                int rgb=(int)value;
                u.set((rgb>>16)/255f,((rgb>>8)&255)/255f,(rgb&255)/255f);
            }else u.set((float)value);
        }
        int ms=elapsed%1000,seconds=elapsed/1000;
        mesh.addVertex(matrix,x-radius,y-radius,0).setColor(color).setUv(-1,-1).setUv2(ms,seconds);
        mesh.addVertex(matrix,x-radius,y+radius,0).setColor(color).setUv(-1,1).setUv2(ms,seconds);
        mesh.addVertex(matrix,x+radius,y+radius,0).setColor(color).setUv(1,1).setUv2(ms,seconds);
        mesh.addVertex(matrix,x+radius,y-radius,0).setColor(color).setUv(1,-1).setUv2(ms,seconds);
        return loaded.layer();
    }
}
