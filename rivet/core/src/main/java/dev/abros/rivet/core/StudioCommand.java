package dev.abros.rivet.core;

import java.util.*;
import java.util.regex.Pattern;

/** Only the first argument forms below are accepted. No nested commands, NBT or arbitrary selectors. */
public record StudioCommand(String line) {
    private static final String PLAYER="(?:[a-zA-Z0-9_]{1,16}|@a)";
    private static final String ID="(?:[a-z0-9_.-]+:)?[a-z0-9_./-]{1,80}";
    private static final String NAME="[a-zA-Z0-9_.-]{1,32}";
    private static final String NUMBER="-?[0-9]{1,6}";
    private static final List<Pattern> POLICY=List.of(
        "time set (day|night|noon|midnight|[0-9]{1,5})",
        "weather (clear|rain|thunder)( [1-9][0-9]{0,3}s?)?",
        "tag "+PLAYER+" (add|remove) "+NAME,
        "scoreboard players (add|remove|set) "+PLAYER+" "+NAME+" "+NUMBER,
        "effect give "+PLAYER+" "+ID+"( [1-9][0-9]{0,3}( [0-9]( (true|false))?)?)?",
        "effect clear "+PLAYER+" "+ID,
        "give "+PLAYER+" "+ID+"( ([1-9]|[1-5][0-9]|6[0-4]))?",
        "playsound "+ID+" (master|music|ambient|voice|player|record|weather|block) "+PLAYER,
        "stopsound "+PLAYER+" (master|music|ambient|voice|player|record|weather|block) "+ID,
        "experience (add|set) "+PLAYER+" "+NUMBER+" (points|levels)",
        "say [^@\\p{Cntrl}]{1,140}",
        "me [^@\\p{Cntrl}]{1,140}"
    ).stream().map(Pattern::compile).toList();

    public StudioCommand{
        if(line.length()>180 || POLICY.stream().noneMatch(p->p.matcher(line).matches()))
            throw new IllegalArgumentException("Invalid Studio command");
    }
    /** Only incomplete or complete prefixes of the server policy are offered. */
    public static List<String> roots(){
        return POLICY.stream().map(p->p.pattern().split(" ",2)[0]).distinct().sorted().toList();
    }
    public static boolean allowedPrefix(String input){
        return input.length()<=180 && POLICY.stream().anyMatch(pattern->{
            var match=pattern.matcher(input);
            return match.matches() || match.hitEnd();
        });
    }
    public static StudioCommand parse(String input){
        var line=input.strip();
        return new StudioCommand(line.startsWith("/")?line.substring(1):line);
    }
    /** A literal player name or @a is resolved against the ready audience at the cue, never against future arrivals. */
    private static int targetIndex(String root){
        return switch(root){
            case "tag","give","stopsound" -> 1;
            case "effect","experience" -> 2;
            case "scoreboard","playsound" -> 3;
            default -> -1;
        };
    }
    public String target(){
        if(message())return "@a";
        var words=line.split(" ");
        int index=targetIndex(words[0]);
        return index<0?"":words[index];
    }
    public boolean message(){return line.startsWith("say ") || line.startsWith("me ");}
    public boolean matches(String player){
        return target().equals("@a") || target().equalsIgnoreCase(player);
    }
    public String resolve(String player){
        if(!player.matches("[A-Za-z0-9_]{1,16}"))throw new IllegalArgumentException("Invalid player name");
        if(message() || !matches(player))return line;
        var words=line.split(" ");
        words[targetIndex(words[0])]=player;
        return String.join(" ",words);
    }
}
