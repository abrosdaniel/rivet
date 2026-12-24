package dev.abros.rivet.core;

/** A single console line. The server dispatcher owns syntax, selectors and argument parsing. */
public record StudioCommand(String line) {
    public static final int MAX_LINE=2048;
    public static boolean allowedPrefix(String input){
        return input.length()<=MAX_LINE && !input.startsWith("/") &&
            input.chars().noneMatch(c->Character.isISOControl(c) || c==0x2028 || c==0x2029);
    }
    public StudioCommand{
        if(!allowedPrefix(line) || line.isBlank() || !line.equals(line.strip()))
            throw new IllegalArgumentException("Invalid Studio command");
    }
    public static StudioCommand parse(String input){
        return new StudioCommand(input.startsWith("/")?input.substring(1):input);
    }
}
