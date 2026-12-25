package dev.abros.rivet.core;

import com.google.gson.*;
import java.util.*;
import java.nio.*;
import java.io.*;
import javax.imageio.ImageIO;

/** A self-contained GLB 2.0 scene. Decode on a worker; no paths, extensions or scripts are resolved. */
public final class StudioModel {
    public record Limits(int triangles,int side,int bones,int animations,int pixels,int nodes,int parts,int tracks,int textures,int vertices,int keys,int drawcalls){}
    public static final Limits HARD=new Limits(2000000,8192,4096,4096,67108864,16384,8192,65536,1024,2000000,1000000,16384);
    public record Image(int width,int height,int[] rgba){}
    public record Part(float[] vertices,int[] indices,int[] distant,int image,float[] tint,int maxJoint){}
    public record Node(int parent,int mesh,int skin,float[] matrix,float[] t,float[] r,float[] s){}
    public record Skin(int[] joints,float[] inverse){}
    public record Track(int node,String path,float[] times,float[] data,boolean step){}
    public record Animation(String name,float duration,List<Track> tracks){}
    public final List<Image> images=new ArrayList<>();
    public final List<List<Part>> meshes=new ArrayList<>();
    public final List<Node> nodes=new ArrayList<>();
    public final List<Skin> skins=new ArrayList<>();
    public final List<Animation> animations=new ArrayList<>();
    public int triangles,pixels;
    public long gpuBytes;
    private JsonObject root;
    private ByteBuffer bin;
    private long floats;
    private int vertexCount;
    private static void require(boolean valid){if(!valid)throw new IllegalArgumentException("Invalid or unsupported GLB");}
    private JsonArray array(String key){return root.has(key)?root.getAsJsonArray(key):new JsonArray();}
    private JsonObject obj(String key,int i){return array(key).get(i).getAsJsonObject();}
    private static int num(JsonObject o,String key,int fallback){return o.has(key)?o.get(key).getAsBigDecimal().intValueExact():fallback;}
    private static float finite(float x){require(Math.abs(x)<=1000000);return x;}
    private static float[] vec(JsonObject o,String key,float... def){
        if(!o.has(key))return def;
        var a=o.getAsJsonArray(key);require(a.size()==def.length);
        for(int i=0;i<def.length;i++)def[i]=finite(a.get(i).getAsFloat());
        if(key.equals("rotation"))rotation(def,0);
        return def;
    }
    private static void rotation(float[] data,int offset){
        float len=0;
        for(int i=0;i<4;i++)len+=data[offset+i]*data[offset+i];
        require(Math.abs(len-1)<.01f);
    }
    private ByteBuffer view(int id){
        var v=obj("bufferViews",id);
        int start=num(v,"byteOffset",0),len=num(v,"byteLength",-1);
        require(num(v,"buffer",-1)==0 && start>=0 && len>0 && len<=bin.limit()-start);
        return bin.slice(start,len).order(ByteOrder.LITTLE_ENDIAN);
    }
    private float[] read(int id,int size,int limit,boolean integer){
        var a=obj("accessors",id);
        require(!a.has("sparse") && a.get("type").getAsString().equals(size==16?"MAT4":size==1?"SCALAR":"VEC"+size));
        int type=num(a,"componentType",0),n=num(a,"count",0),v=num(a,"bufferView",-1);
        boolean normalized=a.has("normalized") && a.get("normalized").getAsBoolean();
        int width=switch(type){case 5121->1;case 5123->2;case 5125,5126->4;default->throw new IllegalArgumentException();};
        require(integer?type!=5126 && !normalized:type==5126 && !normalized || width<=2 && normalized);
        var b=view(v);
        int step=num(obj("bufferViews",v),"byteStride",width*size),offset=num(a,"byteOffset",0);
        require(n>0 && n<=limit && step>=size*width && step<=252 && offset>=0 &&
            offset+(long)(n-1)*step+size*width<=b.limit() && (floats+=(long)n*size)<=32000000);
        float[] out=new float[n*size];
        for(int i=0;i<n;i++)for(int j=0;j<size;j++){
            int k=offset+i*step+j*width;
            out[i*size+j]=switch(type){
                case 5121 -> (b.get(k)&255)/(normalized?255f:1f);
                case 5123 -> (b.getShort(k)&65535)/(normalized?65535f:1f);
                case 5125 -> b.getInt(k);
                default -> finite(b.getFloat(k));
            };
        }
        return out;
    }
    private int[] ids(JsonArray a){
        int[] out=new int[a.size()];
        for(int i=0;i<out.length;i++)out[i]=a.get(i).getAsBigDecimal().intValueExact();
        return out;
    }
    private void image(JsonObject o,Limits limits)throws IOException{
        require(!o.has("uri"));
        var b=view(num(o,"bufferView",-1));
        try(var stream=new javax.imageio.stream.MemoryCacheImageInputStream(new ByteArrayInputStream(b.array(),b.arrayOffset(),b.remaining()))){
            var it=ImageIO.getImageReaders(stream);require(it.hasNext());
            var reader=it.next();
            try{
                require(Set.of("PNG","JPEG").contains(reader.getFormatName().toUpperCase(Locale.ROOT)));
                reader.setInput(stream,true,true);
                int w=reader.getWidth(0),h=reader.getHeight(0);
                require(w>0 && h>0 && w<=limits.side && h<=limits.side && w*h<=limits.pixels-pixels);
                pixels+=w*h;gpuBytes+=4L*w*h;
                var img=reader.read(0);int[] data=img.getRGB(0,0,w,h,null,0,w);
                images.add(new Image(w,h,data));
            }finally{reader.dispose();}
        }
    }
    private Part part(JsonObject o,Limits limits){
        require(num(o,"mode",4)==4 && !o.has("targets"));
        var a=o.getAsJsonObject("attributes");
        float[] xyz=read(num(a,"POSITION",-1),3,limits.vertices-vertexCount,false);
        vertexCount+=xyz.length/3;
        int n=xyz.length/3,tex=-1;
        float[] uv=a.has("TEXCOORD_0")?read(num(a,"TEXCOORD_0",-1),2,n,false):new float[n*2];
        require(uv.length==n*2 && !a.has("JOINTS_1"));
        float[] tint={1,1,1,1};
        if(o.has("material")){
            var mat=obj("materials",num(o,"material",-1));
            if(mat.has("pbrMetallicRoughness")){
                var p=mat.getAsJsonObject("pbrMetallicRoughness");
                tint=vec(p,"baseColorFactor",tint);
                if(p.has("baseColorTexture")){
                    var info=p.getAsJsonObject("baseColorTexture");
                    require(num(info,"texCoord",0)==0 && a.has("TEXCOORD_0"));
                    tex=num(obj("textures",num(info,"index",-1)),"source",-1);
                    require(tex>=0 && tex<images.size());
                }
            }
        }
        boolean skinned=a.has("JOINTS_0");
        float[] joints=skinned?read(num(a,"JOINTS_0",-1),4,n,true):null;
        float[] weights=skinned?read(num(a,"WEIGHTS_0",-1),4,n,false):null;
        require(!skinned || joints.length==4*n && weights.length==4*n);
        float[] idx=o.has("indices")?read(num(o,"indices",-1),1,limits.triangles*3,true):null;
        int count=idx==null?n:idx.length;
        require(count%3==0 && (triangles+=count/3)<=limits.triangles);
        int[] indices=new int[count];
        for(int i=0;i<count;i++){indices[i]=idx==null?i:(int)idx[i];require(indices[i]>=0 && indices[i]<n);}
        int max=-1;
        gpuBytes+=52L*n+4L*count;
        float[] vertices=new float[n*13];
        for(int i=0;i<n;i++){
            int base=13*i;
            System.arraycopy(xyz,i*3,vertices,base,3);
            System.arraycopy(uv,i*2,vertices,base+3,2);
            if(skinned){
                float sum=0;
                for(int j=0;j<4;j++){
                    int k=4*i+j;require(joints[k]>=0 && weights[k]>=0 && weights[k]<=1);
                    max=Math.max(max,(int)joints[k]);sum+=weights[k];
                    vertices[base+5+j]=joints[k];
                }
                require(sum>.001);
                for(int j=0;j<4;j++)vertices[base+9+j]=weights[4*i+j]/sum;
            }
        }
        int[] distant=simplify(vertices,indices);
        if(distant!=indices)gpuBytes+=distant.length*4L;
        return new Part(vertices,indices,distant,tex,tint,max);
    }
    // Cluster positions on a coarse grid without joining UV islands or unrelated joints.
    private static int[] simplify(float[] v,int[] indices){
        if(indices.length<3000)return indices;
        float[] lo={Float.MAX_VALUE,Float.MAX_VALUE,Float.MAX_VALUE},hi={-Float.MAX_VALUE,-Float.MAX_VALUE,-Float.MAX_VALUE};
        for(int i=0;i<v.length;i+=13)for(int j=0;j<3;j++){
            lo[j]=Math.min(lo[j],v[i+j]);hi[j]=Math.max(hi[j],v[i+j]);
        }
        var cells=new HashMap<Long,Integer>();
        int[] remap=new int[v.length/13];
        for(int i=0;i<remap.length;i++){
            int b=i*13;
            long code=(long)v[b+5];
            for(int j=0;j<3;j++)code=code*32+Math.round(30*(v[b+j]-lo[j])/Math.max(1e-8f,hi[j]-lo[j]));
            for(int j=3;j<=4;j++)code=code*257+Math.round(v[b+j]*16);
            var prior=cells.putIfAbsent(code,i);
            remap[i]=prior==null?i:prior;
        }
        int[] reduced=new int[indices.length];int n=0;
        for(int i=0;i<indices.length;i+=3){
            int a=remap[indices[i]],b=remap[indices[i+1]],c=remap[indices[i+2]];
            if(a!=b && a!=c && b!=c){reduced[n++]=a;reduced[n++]=b;reduced[n++]=c;}
        }
        return n<3 || n==indices.length?indices:Arrays.copyOf(reduced,n);
    }
    private StudioModel(byte[] bytes,Limits limits)throws IOException{
        var buf=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        require(bytes.length<=StudioAsset.MAX_BYTES && buf.getInt()==0x46546c67 && buf.getInt()==2 && buf.getInt()==bytes.length);
        int len=buf.getInt();require(len>0 && len<=4194304 && buf.getInt()==0x4e4f534a);
        root=JsonParser.parseString(new String(bytes,20,len,java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
        buf.position(20+len);
        require(buf.getInt()==buf.remaining()-4 && buf.getInt()==0x004e4942);
        bin=buf.slice();
        require(root.getAsJsonObject("asset").get("version").getAsString().equals("2.0") &&
            array("extensionsRequired").isEmpty() && array("buffers").size()==1 && !obj("buffers",0).has("uri")
            && array("images").size()<=limits.textures && array("animations").size()<=limits.animations && array("skins").size()<=limits.bones);
        bin.limit(num(obj("buffers",0),"byteLength",-1));
        for(var e:array("images"))image(e.getAsJsonObject(),limits);
        int bones=0;
        for(var e:array("skins")){
            var skin=e.getAsJsonObject();
            int[] ids=ids(skin.getAsJsonArray("joints"));
            require(ids.length>0 && (bones+=ids.length)<=limits.bones);
            float[] inverse=skin.has("inverseBindMatrices")?read(num(skin,"inverseBindMatrices",-1),16,ids.length,false):null;
            require(inverse==null || inverse.length==ids.length*16);
            skins.add(new Skin(ids,inverse));
        }
        int parts=0;
        for(var e:array("meshes")){
            var mesh=new ArrayList<Part>();
            for(var p:e.getAsJsonObject().getAsJsonArray("primitives")){
                require(++parts<=limits.parts);
                mesh.add(part(p.getAsJsonObject(),limits));
            }
            meshes.add(mesh);
        }
        int n=array("nodes").size();require(n>0 && n<=limits.nodes);
        int[] parents=new int[n];Arrays.fill(parents,-1);
        for(int i=0;i<n;i++){
            var o=obj("nodes",i);
            if(o.has("children"))for(int child:ids(o.getAsJsonArray("children"))){
                require(parents[child]==-1);parents[child]=i;
            }
        }
        var roots=new HashSet<Integer>();
        if(root.has("scenes"))for(int id:ids(obj("scenes",num(root,"scene",0)).getAsJsonArray("nodes")))roots.add(id);
        int drawn=0,drawCalls=0;
        for(int i=0;i<n;i++){
            int top=i,depth=0;
            while(parents[top]>=0){require(++depth<=128);top=parents[top];}
            var o=obj("nodes",i);
            int mesh=roots.isEmpty() || roots.contains(top)?num(o,"mesh",-1):-1,skin=num(o,"skin",-1);
            if(mesh>=0)for(var p:meshes.get(mesh)){
                require(++drawCalls<=limits.drawcalls && (drawn+=p.indices.length/3)<=limits.triangles);
                if(skin>=0)require(p.maxJoint>=0 && p.maxJoint<skins.get(skin).joints.length);
            }
            nodes.add(new Node(parents[i],mesh,skin,o.has("matrix")?vec(o,"matrix",new float[16]):null,
                vec(o,"translation",0,0,0),vec(o,"rotation",0,0,0,1),vec(o,"scale",1,1,1)));
        }
        require(drawn>0);triangles=drawn;
        for(var skin:skins)for(int id:skin.joints)require(id>=0 && id<n);
        int tracks=0;
        for(var e:array("animations")){
            var a=e.getAsJsonObject();float end=0;
            var channels=new ArrayList<Track>();
            for(var ch:a.getAsJsonArray("channels")){
                require(++tracks<=limits.tracks);
                var o=ch.getAsJsonObject();var target=o.getAsJsonObject("target");
                String path=target.get("path").getAsString();
                require(Set.of("translation","rotation","scale").contains(path));
                int node=num(target,"node",-1);require(nodes.get(node).matrix==null);
                var sampler=a.getAsJsonArray("samplers").get(num(o,"sampler",-1)).getAsJsonObject();
                String method=sampler.has("interpolation")?sampler.get("interpolation").getAsString():"LINEAR";
                require(method.equals("LINEAR") || method.equals("STEP"));
                float[] times=read(num(sampler,"input",-1),1,limits.keys,false);
                int size=path.equals("rotation")?4:3;
                float[] values=read(num(sampler,"output",-1),size,times.length,false);
                require(values.length==times.length*size);
                if(size==4)for(int j=0;j<values.length;j+=4)rotation(values,j);
                float prev=-1;
                for(float time:times){require(time>=0 && time>prev);prev=time;}
                end=Math.max(end,prev);
                channels.add(new Track(node,path,times,values,method.equals("STEP")));
            }
            String label=a.has("name")?a.get("name").getAsString():"";
            label=label.substring(0,Math.min(label.length(),64)).replaceAll("[§\\p{Cntrl}]","");
            animations.add(new Animation(label,end,channels));
        }
        root=null;bin=null;
    }
    public static StudioModel decode(byte[] bytes,Limits limits)throws IOException{
        try{return new StudioModel(bytes,limits);}
        catch(RuntimeException|StackOverflowError bad){throw new IOException("Invalid or unsupported GLB",bad);}
    }
    public StudioPackage.Definition definition(String name){
        var params=new ArrayList<StudioPackage.Parameter>();
        if(!animations.isEmpty()){
            params.add(new StudioPackage.Parameter("animation","Animation","number",1,Math.max(2,animations.size()),1));
            params.add(new StudioPackage.Parameter("speed","Speed","number",0,4,1));
            params.add(new StudioPackage.Parameter("repeat","Loop","bool",0,1,1));
        }
        params.add(new StudioPackage.Parameter("depth","Depth","number",.01,10,1));
        int duration=animations.isEmpty()?8000:Math.clamp((int)(animations.getFirst().duration*1000),100,StudioSequence.MAX_TIME);
        return new StudioPackage.Definition(1,"model",name.substring(0,Math.min(40,name.length())),"Studio",duration,4,4,params,null);
    }
}
