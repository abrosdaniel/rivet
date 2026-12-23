package dev.abros.rivet.server;

import dev.abros.rivet.core.StudioPath;
import dev.abros.rivet.network.StudioTerrainWire;
import java.util.*;
import dev.abros.rivet.mixin.StudioTrackingAccessor;
import dev.abros.rivet.mixin.StudioTrackerInvoker;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.phys.AABB;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import it.unimi.dsi.fastutil.shorts.ShortOpenHashSet;
import net.minecraft.server.level.*;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.neoforge.network.PacketDistributor;

/** Server thread only. Terrain and simulation have separate shared budgets. */
public final class StudioTerrain {
    private static final TicketType<ChunkPos> ACTORS=TicketType.create("rivet_studio_actors",
        Comparator.comparingLong(ChunkPos::toLong));
    private static final Set<Region> active=new LinkedHashSet<>();
    private static final int MAX_ACTIVE=64;
    private static boolean actor(Entity e){
        return e instanceof LivingEntity || e instanceof Boat || e instanceof AbstractMinecart;
    }
    public static boolean tracks(ServerPlayer viewer,Entity entity){
        if(views.isEmpty() || viewer==entity || !actor(entity))return false;
        var v=views.get(viewer.getUUID());
        return v!=null && v.player==viewer && v.level==viewer.level() && v.level==entity.level()
            && v.sent.contains(entity.chunkPosition()) && entity.broadcastToPlayer(viewer);
    }
    private static List<StudioTrackerInvoker> trackers(Region r){
        var level=r.level;
        var pos=r.pos;
        var bounds=new AABB(pos.getMinBlockX(),level.getMinBuildHeight(),pos.getMinBlockZ(),
            pos.getMaxBlockX()+1,level.getMaxBuildHeight(),pos.getMaxBlockZ()+1);
        var map=((StudioTrackingAccessor)level.getChunkSource().chunkMap).rivet$trackers();
        var result=new ArrayList<StudioTrackerInvoker>();
        for(var e:level.getEntities((Entity)null,bounds,StudioTerrain::actor)){
            if(pos.equals(e.chunkPosition()) && map.get(e.getId()) instanceof StudioTrackerInvoker tracker)
                result.add(tracker);
        }
        return result;
    }
    private static void refresh(View v,ChunkPos pos,Map<Region,List<StudioTrackerInvoker>> cache){
        if(v.level!=v.player.level() || !v.player.connection.isAcceptingMessages())return;
        for(var tracker:cache.computeIfAbsent(new Region(v.level,pos),StudioTerrain::trackers))
            tracker.rivet$refresh(v.player);
    }
    private static void activate(Set<Region> wanted,int budget){
        active.removeIf(r->{
            if(wanted.contains(r))return false;
            r.level.getChunkSource().removeRegionTicket(ACTORS,r.pos,2,r.pos);
            return true;
        });
        for(var r:wanted){
            if(active.size()>=MAX_ACTIVE || budget==0)break;
            if(active.add(r)){
                r.level.getChunkSource().addRegionTicket(ACTORS,r.pos,2,r.pos);
                budget--;
            }
        }
    }
    private static final TicketType<ChunkPos> TICKET=TicketType.create("rivet_studio",
        Comparator.comparingLong(ChunkPos::toLong));
    private record Region(ServerLevel level,ChunkPos pos){}
    private static final Map<UUID,View> views=new LinkedHashMap<>();
    private static final Set<Region> tickets=new HashSet<>();
    private static int cursor,changesCursor;
    private static final Map<Region,Changes> changed=new LinkedHashMap<>();
    private static final class Changes {
        final Map<SectionPos,ShortOpenHashSet> sections=new LinkedHashMap<>();
        boolean full;
        void add(BlockPos pos){
            if(full)return;
            var set=sections.computeIfAbsent(SectionPos.of(pos),k->new ShortOpenHashSet());
            set.add(SectionPos.sectionRelativePos(pos));
            if(sections.size()>8 || set.size()>512){sections.clear();full=true;}
        }
    }
    public static void changed(ServerLevel level,BlockPos pos){
        if(!level.getServer().isSameThread() || tickets.isEmpty())return;
        var region=new Region(level,new ChunkPos(pos));
        if(tickets.contains(region))changed.computeIfAbsent(region,k->new Changes()).add(pos);
    }
    // Merge changes per section. Slow connections only retain the latest state of each block.
    private static void distributeChanges(List<View> queue,int budget){
        if(!changed.isEmpty()){
            for(var entry:changed.entrySet()){
                var region=entry.getKey();
                var delta=entry.getValue();
                for(var view:queue){
                    if(view.level!=region.level || !view.sent.contains(region.pos))continue;
                    if(delta.full){view.resend.add(region.pos);continue;}
                    for(var section:delta.sections.entrySet()){
                        if(view.deltas.size()>=64 && !view.deltas.containsKey(section.getKey())){
                            view.resend.add(region.pos);break;
                        }
                        view.deltas.computeIfAbsent(section.getKey(),k->new ShortOpenHashSet()).addAll(section.getValue());
                    }
                }
            }
            changed.clear();
        }
        int idle=0;
        while(budget>0 && idle<queue.size()){
            if(changesCursor>=queue.size())changesCursor=0;
            var v=queue.get(changesCursor++);
            idle++;
            var it=v.deltas.entrySet().iterator();
            while(it.hasNext()){
                var entry=it.next();
                var section=entry.getKey();
                var pos=section.chunk();
                if(!v.sent.contains(pos) || v.resend.contains(pos)){it.remove();continue;}
                var chunk=v.level.getChunkSource().getChunkNow(pos.x,pos.z);
                if(chunk==null)continue;
                int index=v.level.getSectionIndexFromSectionY(section.y());
                if(index<0 || index>=chunk.getSections().length){it.remove();continue;}
                v.player.connection.send(new ClientboundSectionBlocksUpdatePacket(section,entry.getValue(),chunk.getSection(index)));
                it.remove();budget--;idle=0;break;
            }
        }
    }
    private static final class View {
        final ServerPlayer player;
        final ServerLevel level;
        final java.util.function.BooleanSupplier available;
        final Set<ChunkPos> sent=new HashSet<>();
        final LinkedHashSet<ChunkPos> wanted=new LinkedHashSet<>();
        final Set<ChunkPos> resend=new LinkedHashSet<>();
        final Map<SectionPos,ShortOpenHashSet> deltas=new LinkedHashMap<>();
        List<ChunkPos> route=List.of();
        ChunkPos center,ahead,previous;
        int expires;
        boolean flight;
        View(ServerPlayer p,java.util.function.BooleanSupplier ready){player=p;level=p.serverLevel();available=ready;}
        void ring(ChunkPos pos,int r){
            if(pos==null)return;
            for(int x=-r;x<=r;x++)for(int z=-r;z<=r;z++)
                if(Math.max(Math.abs(x),Math.abs(z))==r){
                    var point=new ChunkPos(pos.x+x,pos.z+z);
                    if(level.getWorldBorder().isWithinBounds(point.getMiddleBlockPosition(0)))wanted.add(point);
                }
        }
        void releaseAll(Map<Region,List<StudioTrackerInvoker>> cache){
            var previous=List.copyOf(sent);
            sent.clear();
            if(player.level()!=level)return;
            for(var pos:previous)refresh(this,pos,cache);
            if(!previous.isEmpty())drop(null);
        }
        void drop(ChunkPos pos){
            if(player.connection.isAcceptingMessages())
                PacketDistributor.sendToPlayer(player,new StudioTerrainWire(level.dimension().location(),pos,null));
        }
    }
    static boolean enabled(ServerPlayer p){
        return ServerDatabase.settings().number("studio.cameraRadius")>0 && p.connection.hasChannel(StudioTerrainWire.TYPE);
    }
    static boolean allowed(ServerPlayer p,StudioPath.Pose pose){
        int limit=ServerDatabase.settings().number("studio.cameraDistance");
        return (limit==0 || p.distanceToSqr(pose.x(),pose.y(),pose.z())<=(double)limit*limit)
            && p.serverLevel().getWorldBorder().isWithinBounds(net.minecraft.core.BlockPos.containing(pose.x(),pose.y(),pose.z()));
    }
    static void flight(ServerPlayer p,StudioPath.Pose pose){
        if(enabled(p) && allowed(p,pose))focus(p,chunk(pose),null,true);
    }
    private static ChunkPos chunk(StudioPath.Pose pose){
        return new ChunkPos(net.minecraft.util.Mth.floor(pose.x())>>4,net.minecraft.util.Mth.floor(pose.z())>>4);
    }
    static void prepare(ServerPlayer p,StudioPath path,int length,int ms,int count){
        if(path==null)return;
        if(path.at(ms,length)==null){
            for(var c:path.intervals(length))if(c.start()>ms){ms=c.start();break;}
        }
        follow(p,path,length,ms,true,Math.max(6000,horizon(count)));
    }
    static void keepWarm(ServerPlayer p){
        var v=views.get(p.getUUID());
        if(v!=null && !v.flight && v.player==p)v.expires=p.server.getTickCount()+300;
    }
    private static int horizon(int count){
        int packets=ServerDatabase.settings().number("studio.cameraPackets");
        return Math.clamp(1500+(int)Math.ceil(count*450d/packets),2000,10000);
    }
    static void playback(ServerPlayer p,StudioPath path,int length,long ms,boolean playing){
        follow(p,path,length,ms,playing,horizon(views.size()));
    }
    private static void follow(ServerPlayer p,StudioPath path,int length,long ms,boolean playing,int horizon){
        if(!enabled(p) || path==null || !path.dimension().equals(p.serverLevel().dimension().location().toString()))return;
        var body=new StudioPath.Pose(p.getX(),p.getEyeY(),p.getZ(),0,0,0,70);
        var route=new LinkedHashSet<ChunkPos>();
        if(path.at(ms,length)!=null)route.add(chunk(path.sample(ms,length,body)));
        if(playing){
            for(var clip:path.intervals(length)){
                if(clip.end()<=ms || clip.start()>ms+horizon)continue;
                for(long at=Math.max(ms,clip.start());at<=ms+horizon && at<clip.end() && route.size()<12;at+=500)
                    route.add(chunk(path.sample(at,length,body)));
                if(route.size()<12 && clip.end()<=ms+horizon)
                    route.add(chunk(path.sample(clip.end()-1,length,body)));
            }
        }
        if(!route.isEmpty()){
            var points=List.copyOf(route);
            focus(p,points.getFirst(),points.size()>1?points.get(1):null,false,points);
        }else{
            var view=views.get(p.getUUID());
            if(view!=null && view.player==p && !view.flight)view.expires=0;
        }
    }
    private static void focus(ServerPlayer p,ChunkPos center,ChunkPos ahead,boolean flight){
        focus(p,center,ahead,flight,List.of());
    }
    private static void focus(ServerPlayer p,ChunkPos center,ChunkPos ahead,boolean flight,List<ChunkPos> route){
        var v=views.get(p.getUUID());
        if(v==null || v.player!=p || v.level!=p.serverLevel()){
            v=new View(p,()->StudioPreparation.available(p));views.put(p.getUUID(),v);
        }
        v.expires=p.server.getTickCount()+(flight?45:14);
        v.flight=flight;
        if(center.equals(v.center) && Objects.equals(ahead,v.ahead) && route.equals(v.route))return;
        // Retain one available fallback until the replacement centre has been sent.
        if(v.center!=null && !v.center.equals(center) && v.sent.contains(v.center))v.previous=v.center;
        v.route=route;
        v.center=center;v.ahead=ahead;v.wanted.clear();
        int radius=ServerDatabase.settings().number("studio.cameraRadius");
        for(int r=0;r<=radius;r++){
            v.ring(center,r);
            if(r<=1 && !center.equals(ahead))v.ring(ahead,r);
            if(r==1)for(var pos:route)v.ring(pos,0);
        }
    }
    static void leave(ServerPlayer p){
        var view=views.get(p.getUUID());
        if(view!=null && view.flight && view.player==p)view.expires=0;
    }
    static void clear(boolean all){
        var cache=new HashMap<Region,List<StudioTrackerInvoker>>();
        views.values().removeIf(v->{
            if(!all && v.flight)return false;
            v.releaseAll(cache);return true;
        });
        if(views.isEmpty()){activate(Set.of(),0);release(Set.of());}
    }
    private static void release(Set<Region> needed){
        changed.keySet().retainAll(needed);
        tickets.removeIf(r->{
            if(needed.contains(r))return false;
            r.level.getChunkSource().removeRegionTicket(TICKET,r.pos,0,r.pos);return true;
        });
    }
    static void tick(int tick){
        if(views.isEmpty())return;
        var needed=new HashSet<Region>();
        var cache=new HashMap<Region,List<StudioTrackerInvoker>>();
        var ranked=new TreeMap<Integer,LinkedHashSet<Region>>();
        views.values().removeIf(v->{
            var p=v.player;
            if(v.expires<=tick || p.serverLevel()!=v.level || !v.available.getAsBoolean()
                || v.flight && !ServerStudio.can(p,"cameras")){
                v.releaseAll(cache);
                return true;
            }
            var normal=p.getChunkTrackingView();
            if(v.sent.contains(v.center) || normal.contains(v.center))v.previous=null;
            for(var it=v.sent.iterator();it.hasNext();){
                var pos=it.next();
                if(pos.equals(v.previous) && !normal.contains(pos)){
                    needed.add(new Region(v.level,pos));continue;
                }
                if(v.wanted.contains(pos) && !normal.contains(pos))continue;
                it.remove();
                refresh(v,pos,cache);
                v.drop(pos);
            }
            v.resend.retainAll(v.sent);
            v.deltas.keySet().removeIf(section->!v.sent.contains(section.chunk()));
            for(var pos:v.wanted)if(!normal.contains(pos)){
                var region=new Region(v.level,pos);
                needed.add(region);
                if(v.sent.contains(pos)){
                    int distance=Math.max(Math.abs(pos.x-v.center.x),Math.abs(pos.z-v.center.z));
                    ranked.computeIfAbsent(distance,k->new LinkedHashSet<>()).add(region);
                }
            }
            return false;
        });
        // Each camera gets its centre before other views receive peripheral simulation.
        var simulation=new LinkedHashSet<Region>();
        outer:for(var ring:ranked.values())for(var r:ring){
            simulation.add(r);
            if(simulation.size()>=MAX_ACTIVE)break outer;
        }
        activate(simulation,2);
        release(needed);
        if(views.isEmpty() || needed.isEmpty())return;
        var queue=new ArrayList<>(views.values());
        int budget=ServerDatabase.settings().number("studio.cameraPackets"), loads=2;
        // Back off before terrain work starts competing with a full 50 ms server tick.
        if(queue.getFirst().player.server.getAverageTickTimeNanos()>45_000_000L){
            loads=1;
            budget=Math.max(1,budget/2);
        }
        distributeChanges(queue,budget*4);
        var packets=new HashMap<Region,StudioTerrainWire>();
        var loadedActors=new HashMap<Region,Boolean>();
        int idle=0;
        int first=cursor%queue.size();
        while(budget>0 && idle<queue.size()){
            if(cursor>=queue.size())cursor=0;
            var v=queue.get(cursor++);
            idle++;
            ChunkPos best=null;
            int rank=Integer.MAX_VALUE;
            for(var pos:v.wanted){
                if(v.player.getChunkTrackingView().contains(pos))continue;
                var region=new Region(v.level,pos);
                var source=v.level.getChunkSource();
                if(!tickets.contains(region)){
                    if(loads<=0 || tickets.size()>=256)continue;
                    source.addRegionTicket(TICKET,pos,0,pos);
                    tickets.add(region);loads--;
                }
                if(v.sent.contains(pos) && !v.resend.contains(pos))continue;
                var chunk=source.getChunkNow(pos.x,pos.z);
                if(chunk==null || !chunk.isLightCorrect())continue;
                int priority=pos.equals(v.center)?0:pos.equals(v.ahead)?1:
                    loadedActors.computeIfAbsent(region,r->!cache.computeIfAbsent(r,StudioTerrain::trackers).isEmpty())?2:
                    v.route.contains(pos)?3:4;
                if(priority<rank){rank=priority;best=pos;}
                if(rank==0)break;
            }
            if(best==null)continue;
            var target=new Region(v.level,best);
            var packet=packets.computeIfAbsent(target,r->{
                var source=r.level.getChunkSource();
                var chunk=source.getChunkNow(r.pos.x,r.pos.z);
                return chunk==null?null:new StudioTerrainWire(r.level.dimension().location(),r.pos,
                    new ClientboundLevelChunkWithLightPacket(chunk,source.getLightEngine(),null,null));
            });
            if(packet==null)continue;
            PacketDistributor.sendToPlayer(v.player,packet);
            v.resend.remove(best);
            if(v.sent.add(best))refresh(v,best,cache);
            idle=0;budget--;
        }
        // An entire pass waiting on generation must not always favour the same author.
        if(idle==queue.size())cursor=(first+1)%queue.size();
    }
    private StudioTerrain(){}
}
