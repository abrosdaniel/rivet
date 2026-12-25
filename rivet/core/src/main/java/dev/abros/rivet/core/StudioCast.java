package dev.abros.rivet.core;

import java.util.*;

/** Roles are specific to a run. Being cast never grants a server permission. */
public record StudioCast(UUID director, Map<UUID,Set<Role>> assignments,Map<UUID,Set<Option>> options,Set<UUID> exceptions,boolean group) {
    public StudioCast(UUID director,Map<UUID,Set<Role>> assignments,Map<UUID,Set<Option>> options,Set<UUID> exceptions){
        this(director,assignments,options,exceptions,false);
    }
    public StudioCast(UUID director,Map<UUID,Set<Role>> assignments,Map<UUID,Set<Option>> options){
        this(director,assignments,options,null);
    }
    public boolean everyone(){return exceptions!=null;}
    public boolean accepts(UUID player){
        return director.equals(player) || (everyone()?!exceptions.contains(player):assignments.containsKey(player));
    }
    public enum Option { FREE, SILENT, CLEAR_SCREEN }
    public StudioCast(UUID director,Map<UUID,Set<Role>> assignments){
        this(director,assignments,Map.of());
    }
    public boolean includes(UUID id,StudioProject.Cue cue){
        var flags=options.getOrDefault(id,Set.of());
        if(cue.sound()!=null)return !flags.contains(Option.SILENT);
        return !flags.contains(Option.CLEAR_SCREEN) || cue.effect()!=null && cue.effect().anchor()!=null;
    }
    public enum Role { HOST, MONSTER, OPERATOR, PARTICIPANT }
    public StudioCast {
        Objects.requireNonNull(director);
        if(exceptions!=null){
            exceptions=Set.copyOf(exceptions);
            if(exceptions.contains(director) || !Collections.disjoint(exceptions,assignments.keySet()))throw new IllegalArgumentException();
        }

        var copy=new HashMap<UUID,Set<Role>>();
        assignments.forEach((id,roles)->{
            if(roles.isEmpty())throw new IllegalArgumentException("Missing role");
            copy.put(id,Set.copyOf(roles));
        });
        copy.putIfAbsent(director,Set.of(Role.PARTICIPANT));

        assignments=Map.copyOf(copy);
        boolean open=exceptions!=null;
        // A directed performance can have a single participant. Never downgrade a multi-user cast.
        group=group || open || assignments.size()>1;
        var settings=new HashMap<UUID,Set<Option>>();
        options.forEach((id,flags)->{
            if(!copy.containsKey(id) && !open)throw new IllegalArgumentException("Unknown viewer");
            settings.put(id,Set.copyOf(flags));
        });
        options=Map.copyOf(settings);
    }
    public Optional<UUID> soloActor(){
        var actors=assignments.entrySet().stream().filter(entry->entry.getValue().contains(Role.MONSTER)).toList();
        return actors.size()==1?Optional.of(actors.getFirst().getKey()):Optional.empty();
    }
    public boolean controlsBody(UUID id) {
        var roles=assignments.get(id);
        return options.getOrDefault(id,Set.of()).contains(Option.FREE) || roles!=null && (roles.contains(Role.MONSTER) || roles.contains(Role.OPERATOR));
    }
}
