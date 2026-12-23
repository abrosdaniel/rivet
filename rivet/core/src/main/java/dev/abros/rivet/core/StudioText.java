package dev.abros.rivet.core;

import java.util.*;
import java.util.function.UnaryOperator;

/** Plain text plus optional, non-overlapping UTF-16 ranges, as used by the game editor. */
public record StudioText(String text,List<Span> spans) {
    public static final int LIMIT=StudioSequence.DOCUMENT_BYTES;
    public record Style(Integer color,boolean bold,boolean italic,boolean underline,boolean strike){
        public static final Style DEFAULT=new Style(null,false,false,false,false);
        public Style {
            if(color!=null && (color<0 || color>0xffffff))throw new IllegalArgumentException("Invalid RGB");
        }
    }
    public record Span(int from,int to,Style style){
        public Span{
            Objects.requireNonNull(style);
            if(from<0 || to<=from || style.equals(Style.DEFAULT))throw new IllegalArgumentException("Invalid text run");
        }
    }
    public StudioText{
        if(text.length()>LIMIT)throw new IllegalArgumentException("Text too long");
        spans=spans==null?List.of():List.copyOf(spans);
        int end=0;
        for(var span:spans){
            if(span.from<end || span.to>text.length() || !boundary(text,span.from) || !boundary(text,span.to))
                throw new IllegalArgumentException("Invalid text range");
            end=span.to;
        }
    }
    /** Keep cursor offsets stable when a paste is truncated or half of a pair is deleted. */
    public static String cleanInput(String value){
        return value.replaceAll("[\\p{Cs}]","\uFFFD");
    }
    private static boolean boundary(String text,int i){
        return i==0 || i==text.length() || !Character.isSurrogatePair(text.charAt(i-1),text.charAt(i));
    }
    private Style[] styles(){
        var values=new Style[text.length()];
        Arrays.fill(values,Style.DEFAULT);
        for(var span:spans)Arrays.fill(values,span.from,span.to,span.style);
        return values;
    }
    private static StudioText compact(String value,Style[] styles){
        var ranges=new ArrayList<Span>();
        for(int i=0;i<styles.length;){
            int end=i+1;
            while(end<styles.length && styles[i].equals(styles[end]))end++;
            if(!styles[i].equals(Style.DEFAULT))ranges.add(new Span(i,end,styles[i]));
            i=end;
        }
        return new StudioText(value,ranges);
    }
    public StudioText paint(int from,int to,UnaryOperator<Style> change){
        if(from<0 || to>text.length() || from>to || !boundary(text,from) || !boundary(text,to))
            throw new IllegalArgumentException("Invalid selection");
        var styles=styles();
        for(int i=from;i<to;i++)styles[i]=change.apply(styles[i]);
        return compact(text,styles);
    }
    public boolean all(int from,int to,java.util.function.Predicate<Style> test){
        var values=styles();
        for(int i=from;i<to;i++)if(!test.test(values[i]))return false;
        return to>from;
    }
    /** The cursor is after the inserted portion. This disambiguates edits in repeated words. */
    public StudioText edited(String value,int cursor){
        if(value.equals(text))return this;
        if(value.length()>LIMIT)throw new IllegalArgumentException("Text too long");
        int a=0,b=text.length(),c=value.length();
        while(b>0 && c>cursor && text.charAt(b-1)==value.charAt(c-1)){b--;c--;}
        if(!boundary(text,b) || !boundary(value,c)){b++;c++;}
        while(a<Math.min(b,c) && text.charAt(a)==value.charAt(a))a++;
        if(!boundary(text,a) || !boundary(value,a))a--;
        var prior=styles();
        var result=new Style[value.length()];
        System.arraycopy(prior,0,result,0,a);
        Arrays.fill(result,a,c,a<b?prior[a]:a>0?prior[a-1]:Style.DEFAULT);
        System.arraycopy(prior,b,result,c,text.length()-b);
        return compact(value,result);
    }
}
