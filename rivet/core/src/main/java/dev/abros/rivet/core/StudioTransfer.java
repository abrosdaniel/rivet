package dev.abros.rivet.core;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;

/** One ordered stream per connection and direction. No allocation based on a claimed length. */
public final class StudioTransfer {
    public static final int PART=24*1024;
    private static final int LIMIT=4*1024*1024;
    private final ByteArrayOutputStream data=new ByteArrayOutputStream();
    private int index;
    private long started=System.nanoTime();

    public static List<byte[]> split(String text) {
        byte[] raw=text.getBytes(StandardCharsets.UTF_8);
        if(raw.length>LIMIT)throw new IllegalArgumentException("Studio packet too large");
        var buffer=new ByteArrayOutputStream();
        try(var out=new DeflaterOutputStream(buffer)){out.write(raw);}
        catch(IOException error){throw new UncheckedIOException(error);}
        var packed=buffer.toByteArray();
        var parts=new ArrayList<byte[]>();
        for(int i=0;i<packed.length;i+=PART)
            parts.add(Arrays.copyOfRange(packed,i,Math.min(packed.length,i+PART)));
        return parts;
    }

    public String accept(int sequence,boolean last,byte[] block)throws IOException{
        if(sequence!=index++ || block.length==0 || block.length>PART || !last && block.length!=PART
            || System.nanoTime()-started>30_000_000_000L || data.size()+block.length>LIMIT+PART)
            throw new IOException("Invalid Studio part");
        data.write(block);
        if(!last)return null;
        var inflater=new Inflater();
        try{
            inflater.setInput(data.toByteArray());
            var raw=new ByteArrayOutputStream();
            byte[] buf=new byte[PART];
            while(!inflater.finished()){
                int n=inflater.inflate(buf);
                if(n==0 && inflater.finished())break;
                if(n==0 || raw.size()+n>LIMIT)throw new IOException("Invalid Studio stream");
                raw.write(buf,0,n);
            }
            if(inflater.getRemaining()!=0)throw new IOException("Trailing Studio data");
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw.toByteArray())).toString();
        }catch(DataFormatException invalid){throw new IOException(invalid);}
        finally{inflater.end();}
    }
}
