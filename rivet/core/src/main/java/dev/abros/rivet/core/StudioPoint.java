package dev.abros.rivet.core;

public record StudioPoint(String dimension,double x,double y,double z){
    public StudioPoint{
        if(dimension.length()>128 || !dimension.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")
            || !(Math.abs(x)<=30_000_000 && Math.abs(z)<=30_000_000 && Math.abs(y)<=32768))
            throw new IllegalArgumentException("Invalid Studio point");
    }
}
