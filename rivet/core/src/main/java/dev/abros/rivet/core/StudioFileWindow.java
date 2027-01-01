package dev.abros.rivet.core;

import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

/** Bounded file windows. Offsets are bytes, not packet numbers. Worker threads only. */
public final class StudioFileWindow {
    public static final int WINDOW=32*StudioAsset.PART;
    private StudioFileWindow(){}
    public static byte[] read(Path file,long offset,long size,int maximum)throws IOException{
        if(offset<0 || offset>=size || maximum<1 || maximum>WINDOW)throw new IOException("Invalid window");
        var buffer=ByteBuffer.allocate((int)Math.min(maximum,size-offset));
        try(var channel=FileChannel.open(file,READ,NOFOLLOW_LINKS)){
            if(channel.size()!=size)throw new IOException("Changed source");
            channel.position(offset);
            while(buffer.hasRemaining())if(channel.read(buffer)<0)throw new EOFException();
        }
        return buffer.array();
    }
    public static Path partial(Path target){return target.resolveSibling(target.getFileName()+".part");}
    public static long resume(Path target,long size)throws IOException{
        var file=partial(target);
        long offset=Files.isRegularFile(file,NOFOLLOW_LINKS)?Files.size(file):0;
        if(offset>=size)offset=0;
        offset-=offset%StudioAsset.PART;
        if(Files.getFileStore(target.getParent()).getUsableSpace()<size-offset+(256L<<20))throw new IOException("Disk full");
        return offset;
    }
    public static void append(Path target,long offset,byte[] data,long size,String hash)throws IOException{
        if(offset<0 || offset>size-data.length || data.length>WINDOW || data.length==0)throw new IOException("Invalid window");
        var file=partial(target);
        try(var channel=FileChannel.open(file,CREATE,WRITE,NOFOLLOW_LINKS)){
            if(channel.size()<offset)throw new IOException("Missing data");
            channel.truncate(offset).position(offset);
            var buffer=ByteBuffer.wrap(data);
            while(buffer.hasRemaining())channel.write(buffer);
        }
        if(offset+data.length==size){
            if(!hash.equals(Hashes.sha256(file))){
                Files.deleteIfExists(file);
                throw new IOException("Media changed");
            }
            Files.move(file,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
