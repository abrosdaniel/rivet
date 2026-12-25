package dev.abros.rivet.client;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.abros.rivet.core.*;
import java.util.*;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import static org.lwjgl.opengl.GL33.*;

/** Render-thread resources shared by all instances of one server asset. */
final class StudioMeshes {
    static int distance=256,cacheMiB=256,idleSeconds=120;
    static int lodRangeSquared(){
        var mc=net.minecraft.client.Minecraft.getInstance();
        int fps=mc.getFps();
        int base=switch(mc.options.particles().get()){
            case MINIMAL -> 24*24;
            case DECREASED -> 56*56;
            default -> 96*96;
        };
        return fps>0 && fps<30?base/4:fps>=30 && fps<50?base/2:base;
    }
    private static final Map<StudioAsset,StudioMeshes> cache=new LinkedHashMap<>(16,.75f,true);
    private static int shader,instances,bones;
    private static final String VERTEX="""
        #version 150
        in vec3 position;
        in vec2 uv;
        in vec4 joints;
        in vec4 weights;
        in mat4 instance;
        uniform mat4 projectionView;
        uniform mat4 node;
        uniform sampler2D palette;
        uniform bool skinned;
        out vec2 tex;
        mat4 bone(int i){
            return mat4(texelFetch(palette,ivec2(0,i),0),texelFetch(palette,ivec2(1,i),0),
                        texelFetch(palette,ivec2(2,i),0),texelFetch(palette,ivec2(3,i),0));
        }
        void main(){
            mat4 pose=node;
            if(skinned)pose=bone(int(joints.x))*weights.x+bone(int(joints.y))*weights.y+
                            bone(int(joints.z))*weights.z+bone(int(joints.w))*weights.w;
            gl_Position=projectionView*instance*pose*vec4(position,1);
            tex=uv;
        }
        """;
    private static final String FRAGMENT="""
        #version 150
        uniform sampler2D base;
        uniform vec4 tint;
        uniform bool textured;
        in vec2 tex;
        out vec4 result;
        void main(){
            result=tint;
            if(textured)result*=texture(base,tex);
            if(result.a<0.01)discard;
        }
        """;
    private static int compile(int kind,String text){
        int id=glCreateShader(kind);glShaderSource(id,text);glCompileShader(id);
        if(glGetShaderi(id,GL_COMPILE_STATUS)==0){
            String log=glGetShaderInfoLog(id);glDeleteShader(id);throw new IllegalStateException(log);
        }
        return id;
    }
    private static void init(){
        if(shader!=0)return;
        int v=compile(GL_VERTEX_SHADER,VERTEX),f=0,p=0;
        try{
            f=compile(GL_FRAGMENT_SHADER,FRAGMENT);
            p=glCreateProgram();glAttachShader(p,v);glAttachShader(p,f);
            String[] attributes={"position","uv","joints","weights","instance"};
            for(int i=0;i<attributes.length;i++)glBindAttribLocation(p,i,attributes[i]);
            glLinkProgram(p);
            if(glGetProgrami(p,GL_LINK_STATUS)==0)throw new IllegalStateException(glGetProgramInfoLog(p));
            instances=glGenBuffers();bones=glGenTextures();
            glBindTexture(GL_TEXTURE_2D,bones);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
            shader=p;p=0;
        }finally{glDeleteShader(v);if(f!=0)glDeleteShader(f);if(p!=0)glDeleteProgram(p);}
    }
    private static final Map<String,Integer> locations=new HashMap<>();
    private static int revision;
    static int revision(){return revision;}
    private static int loc(String name){
        return locations.computeIfAbsent(name,key->glGetUniformLocation(shader,key));
    }
    static boolean ready(StudioAsset file){return cache.containsKey(file);}
    static StudioModel model(StudioAsset file){
        var m=cache.get(file);return m==null?null:m.model;
    }
    private record Geometry(int vao,int vertices,int index,int far){}
    private final Map<StudioModel.Part,Geometry> parts=new IdentityHashMap<>();
    private final StudioModel model;
    private final int[] textures;
    private long lastUse;
    private StudioMeshes(StudioModel model){
        this.model=model;textures=new int[model.images.size()];lastUse=ClientStudio.now();
    }
    static void install(StudioAsset asset,StudioModel data,Set<StudioAsset> pinned){
        if(ready(asset))return;
        evict(pinned,true,data.gpuBytes);
        var mesh=new StudioMeshes(data);
        int vao=glGetInteger(GL_VERTEX_ARRAY_BINDING),buffer=glGetInteger(GL_ARRAY_BUFFER_BINDING);
        int tex=glGetInteger(GL_TEXTURE_BINDING_2D),alignment=glGetInteger(GL_UNPACK_ALIGNMENT);
        int row=glGetInteger(GL_UNPACK_ROW_LENGTH),sx=glGetInteger(GL_UNPACK_SKIP_PIXELS),sy=glGetInteger(GL_UNPACK_SKIP_ROWS);
        try{
            init();
            glPixelStorei(GL_UNPACK_ALIGNMENT,4);glPixelStorei(GL_UNPACK_ROW_LENGTH,0);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS,0);glPixelStorei(GL_UNPACK_SKIP_ROWS,0);
            for(int i=0;i<mesh.textures.length;i++){
                var image=data.images.get(i);
                glBindTexture(GL_TEXTURE_2D,mesh.textures[i]=glGenTextures());
                glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_LINEAR);
                glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,image.width(),image.height(),0,GL_BGRA,GL_UNSIGNED_INT_8_8_8_8_REV,image.rgba());
            }
            for(var group:data.meshes)for(var part:group){
                var g=new Geometry(glGenVertexArrays(),glGenBuffers(),glGenBuffers(),part.distant()==part.indices()?0:glGenBuffers());
                mesh.parts.put(part,g);glBindVertexArray(g.vao);
                glBindBuffer(GL_ARRAY_BUFFER,g.vertices);
                glBufferData(GL_ARRAY_BUFFER,part.vertices(),GL_STATIC_DRAW);
                int[] widths={3,2,4,4};
                for(int i=0,offset=0;i<4;i++){
                    glEnableVertexAttribArray(i);glVertexAttribPointer(i,widths[i],GL_FLOAT,false,52,offset);offset+=widths[i]*4;
                }
                glBindBuffer(GL_ARRAY_BUFFER,instances);
                for(int i=0;i<4;i++){
                    glEnableVertexAttribArray(i+4);glVertexAttribPointer(i+4,4,GL_FLOAT,false,64,i*16L);glVertexAttribDivisor(i+4,1);
                }
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER,g.index);glBufferData(GL_ELEMENT_ARRAY_BUFFER,part.indices(),GL_STATIC_DRAW);
                if(g.far!=0){glBindBuffer(GL_ELEMENT_ARRAY_BUFFER,g.far);glBufferData(GL_ELEMENT_ARRAY_BUFFER,part.distant(),GL_STATIC_DRAW);}
            }
            StudioSkyShader.models.put(asset,data.definition(asset.name()));
            cache.put(asset,mesh);revision++;
        }catch(RuntimeException ex){mesh.close();throw ex;}
        finally{
            glBindVertexArray(vao);glBindBuffer(GL_ARRAY_BUFFER,buffer);glBindTexture(GL_TEXTURE_2D,tex);
            glPixelStorei(GL_UNPACK_ALIGNMENT,alignment);glPixelStorei(GL_UNPACK_ROW_LENGTH,row);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS,sx);glPixelStorei(GL_UNPACK_SKIP_ROWS,sy);
        }
    }
    private void close(){
        for(var g:parts.values()){
            glDeleteBuffers(g.vertices);glDeleteBuffers(g.index);if(g.far!=0)glDeleteBuffers(g.far);
            glDeleteVertexArrays(g.vao);
        }
        for(int t:textures)glDeleteTextures(t);
    }
    static void evict(Set<StudioAsset> pinned,boolean adding,long additional){
        if(cache.isEmpty())return;
        long total=additional;
        for(var mesh:cache.values())total+=mesh.model.gpuBytes;
        var iterator=cache.entrySet().iterator();
        while(iterator.hasNext()){
            var pair=iterator.next();
            if(pinned.contains(pair.getKey()))continue;
            var m=pair.getValue();
            if(adding?total>cacheMiB*1048576L || cache.size()>=64:ClientStudio.now()-m.lastUse>idleSeconds*1000L){
                total-=m.model.gpuBytes;m.close();StudioSkyShader.models.remove(pair.getKey());iterator.remove();revision++;
            }
        }
        if(total>1073741824L)throw new IllegalStateException("Model memory limit");
    }
    static void reset(){
        locations.clear();revision++;
        batches.clear();cache.values().forEach(StudioMeshes::close);cache.clear();StudioSkyShader.models.clear();
        if(shader!=0){glDeleteProgram(shader);glDeleteBuffers(instances);glDeleteTextures(bones);shader=instances=bones=0;}
        distance=256;cacheMiB=256;idleSeconds=120;
    }
    private record Batch(StudioMeshes mesh,int animation,int ms,boolean far,float opacity){}
    private static final Map<Batch,List<Matrix4f>> batches=new LinkedHashMap<>();
    static void submit(StudioEffect.Sample sample,Matrix4f matrix,boolean far){
        var binding=sample.effect().binding();
        var mesh=cache.get(binding.file());if(mesh==null)return;
        mesh.lastUse=ClientStudio.now();
        int index=0,ms=0;boolean repeat=true;
        for(var p:StudioSkyShader.models.get(binding.file()).parameters()){
            double value=binding.value(p,sample.elapsed());
            switch(p.id()){
                case "animation" -> index=Math.clamp(Math.round(value)-1,0,mesh.model.animations.size()-1);
                case "speed" -> ms=(int)binding.traveled(p,sample.elapsed());
                case "repeat" -> repeat=value>=.5;
                case "depth" -> matrix.scale(1,1,(float)value);
            }
        }
        if(!mesh.model.animations.isEmpty()){
            int length=Math.max(1,Math.round(mesh.model.animations.get(index).duration()*1000));
            ms=repeat?ms%length:Math.min(ms,length);
        }
        batches.computeIfAbsent(new Batch(mesh,index,ms,far,sample.strength()),k->new ArrayList<>()).add(matrix);
    }
    private Matrix4f[] pose(int animation,float time){
        int count=model.nodes.size();
        var result=new Matrix4f[count];
        float[][] t=new float[count][],s=new float[count][],r=new float[count][];
        for(int i=0;i<count;i++){
            var n=model.nodes.get(i);t[i]=n.t();s[i]=n.s();r[i]=n.r();
        }
        if(!model.animations.isEmpty())for(var ch:model.animations.get(animation).tracks()){
            float[] times=ch.times(),v=ch.data();
            int a=Arrays.binarySearch(times,time);if(a<0)a=Math.max(0,-a-2);
            int b=Math.min(times.length-1,a+1);
            float mix=a==b || ch.step()?0:Math.clamp((time-times[a])/(times[b]-times[a]),0,1);
            int node=ch.node();
            if(ch.path().equals("rotation")){
                var q=quat(v,4*a).slerp(quat(v,4*b),mix);
                r[node]=new float[]{q.x,q.y,q.z,q.w};
            }else{
                float[] value=new float[3];
                for(int j=0;j<3;j++)value[j]=v[a*3+j]+(v[b*3+j]-v[a*3+j])*mix;
                if(ch.path().equals("scale"))s[node]=value;else t[node]=value;
            }
        }
        for(int i=0;i<count;i++){
            var m=result[i]=new Matrix4f();
            var n=model.nodes.get(i);
            if(n.matrix()!=null)m.set(n.matrix());
            else m.translation(t[i][0],t[i][1],t[i][2]).rotate(quat(r[i],0)).scale(s[i][0],s[i][1],s[i][2]);
        }
        boolean[] resolved=new boolean[count];
        for(int i=0;i<count;i++)world(i,result,resolved);
        return result;
    }
    private static Quaternionf quat(float[] v,int i){return new Quaternionf(v[i],v[i+1],v[i+2],v[i+3]).normalize();}
    private void world(int i,Matrix4f[] matrices,boolean[] resolved){
        if(resolved[i])return;
        int parent=model.nodes.get(i).parent();
        if(parent>=0){world(parent,matrices,resolved);matrices[parent].mul(matrices[i],matrices[i]);}
        resolved[i]=true;
    }
    private void draw(Batch key,List<Matrix4f> models){
        var matrices=pose(key.animation,key.ms*.001f);
        float[] data=new float[models.size()*16];
        for(int i=0;i<models.size();i++)models.get(i).get(data,i*16);
        glBindBuffer(GL_ARRAY_BUFFER,instances);glBufferData(GL_ARRAY_BUFFER,data,GL_STREAM_DRAW);
        for(int i=0;i<matrices.length;i++){
            var node=model.nodes.get(i);if(node.mesh()<0)continue;
            glUniformMatrix4fv(loc("node"),false,matrices[i].get(new float[16]));
            glUniform1i(loc("skinned"),node.skin()>=0?1:0);
            if(node.skin()>=0){
                var skin=model.skins.get(node.skin());
                float[] palette=new float[16*skin.joints().length];
                for(int j=0;j<skin.joints().length;j++){
                    var mat=new Matrix4f(matrices[skin.joints()[j]]);
                    if(skin.inverse()!=null)mat.mul(new Matrix4f().set(skin.inverse(),16*j));
                    mat.get(palette,16*j);
                }
                glActiveTexture(GL_TEXTURE1);glBindTexture(GL_TEXTURE_2D,bones);
                glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA32F,4,skin.joints().length,0,GL_RGBA,GL_FLOAT,palette);
                glActiveTexture(GL_TEXTURE0);
            }
            for(var part:model.meshes.get(node.mesh())){
                var g=parts.get(part);var tint=part.tint();
                glBindVertexArray(g.vao);
                glUniform4f(loc("tint"),tint[0],tint[1],tint[2],tint[3]*key.opacity);
                glUniform1i(loc("textured"),part.image()<0?0:1);
                if(part.image()>=0)glBindTexture(GL_TEXTURE_2D,textures[part.image()]);
                boolean low=key.far && g.far!=0;
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER,low?g.far:g.index);
                glDrawElementsInstanced(GL_TRIANGLES,low?part.distant().length:part.indices().length,GL_UNSIGNED_INT,0L,models.size());
            }
        }
    }
    static void flush(){
        if(batches.isEmpty())return;
        int old=glGetInteger(GL_CURRENT_PROGRAM),vao=glGetInteger(GL_VERTEX_ARRAY_BINDING),buffer=glGetInteger(GL_ARRAY_BUFFER_BINDING);
        int active=glGetInteger(GL_ACTIVE_TEXTURE);
        glActiveTexture(GL_TEXTURE1);int tex1=glGetInteger(GL_TEXTURE_BINDING_2D);
        glActiveTexture(GL_TEXTURE0);int tex0=glGetInteger(GL_TEXTURE_BINDING_2D);
        boolean cull=glIsEnabled(GL_CULL_FACE),blend=glIsEnabled(GL_BLEND),depth=glIsEnabled(GL_DEPTH_TEST);
        int src=glGetInteger(GL_BLEND_SRC_RGB),dst=glGetInteger(GL_BLEND_DST_RGB),sa=glGetInteger(GL_BLEND_SRC_ALPHA),da=glGetInteger(GL_BLEND_DST_ALPHA);
        try{
            glEnable(GL_DEPTH_TEST);glEnable(GL_BLEND);glDisable(GL_CULL_FACE);
            glBlendFunc(GL_SRC_ALPHA,GL_ONE_MINUS_SRC_ALPHA);
            glUseProgram(shader);glUniform1i(loc("palette"),1);glUniform1i(loc("base"),0);
            var pv=new Matrix4f(RenderSystem.getProjectionMatrix()).mul(RenderSystem.getModelViewMatrix());
            glUniformMatrix4fv(loc("projectionView"),false,pv.get(new float[16]));
            batches.forEach((key,list)->key.mesh.draw(key,list));
        }finally{
            batches.clear();glBindVertexArray(vao);glUseProgram(old);glBindBuffer(GL_ARRAY_BUFFER,buffer);
            glBindTexture(GL_TEXTURE_2D,tex0);glActiveTexture(GL_TEXTURE1);glBindTexture(GL_TEXTURE_2D,tex1);glActiveTexture(active);
            if(cull)glEnable(GL_CULL_FACE);if(!blend)glDisable(GL_BLEND);if(!depth)glDisable(GL_DEPTH_TEST);
            glBlendFuncSeparate(src,dst,sa,da);
        }
    }
}
