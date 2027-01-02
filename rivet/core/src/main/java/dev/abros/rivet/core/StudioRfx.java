package dev.abros.rivet.core;

import java.util.*;
import java.util.regex.Pattern;

/** Typed, bounded expression language. No identifiers or shader directives from the wire survive emission. */
final class StudioRfx {
    private static final Pattern TOKEN=Pattern.compile("\\s+|//[^\\n]*|[A-Za-z][A-Za-z0-9_]*|[0-9]*\\.[0-9]+|[0-9]+|[-+*/]=?|[=;(){},.]");
    private static final List<String> TYPES=List.of("","float","vec2","vec3","vec4");
    private record Value(int size,String code){}
    private final Map<String,Value> vars=new HashMap<>();
    private final Set<String> writable=new HashSet<>();
    private final List<String> tokens=new ArrayList<>();
    private final List<Integer> lines=new ArrayList<>();
    private final StringBuilder output=new StringBuilder();
    private final boolean texture;
    private int pos,depth,cost,weight=1,count;

    record Analysis(String program,Set<String> used,Set<String> referenced){}
    private final Map<String,Integer> dependencies=new HashMap<>();
    private final Set<String> reads=new HashSet<>(),referenced=new HashSet<>();
    private final List<Assignment> loop=new ArrayList<>();
    private record Assignment(String target,Set<String> inputs){}
    private int dependenciesOf(Set<String> names){
        int bits=0;
        for(var name:names)bits|=dependencies.getOrDefault(name,0);
        return bits;
    }
    private int resultBits;
    static Analysis analyze(String source,List<StudioPackage.Parameter> params,boolean texture){
        var compiler=new StudioRfx(source,params,texture);
        var used=new HashSet<String>();
        for(int i=0;i<params.size();i++)if((compiler.resultBits & (1<<i))!=0)used.add(params.get(i).id());
        return new Analysis(compiler.output.toString(),Set.copyOf(used),Set.copyOf(compiler.referenced));
    }
    static String compile(String source,List<StudioPackage.Parameter> params,boolean texture){
        return new StudioRfx(source,params,texture).output.toString();
    }
    private StudioRfx(String source,List<StudioPackage.Parameter> params,boolean texture){
        this.texture=texture;
        var matcher=TOKEN.matcher(source);
        int line=1;
        for(int i=0;i<source.length();){
            require(matcher.region(i,source.length()).lookingAt(),"invalid character at line "+line);
            String tok=matcher.group();
            if(!tok.isBlank() && !tok.startsWith("//")){
                tokens.add(tok);lines.add(line);
                require(tokens.size()<=2400,"token budget");
            }
            line+=(int)tok.chars().filter(ch->ch=='\n').count();
            i=matcher.end();
        }
        lines.add(line);
        vars.put("p",new Value(2,"p"));
        vars.put("time",new Value(1,"secondsLocal"));
        vars.put("px",new Value(1,"px"));
        vars.put("hue",new Value(3,"hue"));
        if(texture)output.append("uniform sampler2D MaterialTexture;\n");
        for(int i=0;i<params.size();i++){
            var param=params.get(i);
            dependencies.put(param.id(),1<<i);
            int size=param.type().equals("color")?3:1;
            require(!Set.of("k","return","repeat","float","vec2","vec3","vec4").contains(param.id()) && vars.putIfAbsent(param.id(),new Value(size,"u"+i))==null,"reserved parameter");
            output.append("uniform ").append(TYPES.get(size)).append(" u").append(i).append(";\n");
        }
        output.append("vec4 effect(vec2 p,float secondsLocal,vec3 hue,float px){\n");
        while(!eat("return")){
            if(eat("repeat")){
                String n=next();
                require(n.matches("[1-8]") && !vars.containsKey("k"),"repeat count or k");
                weight=Integer.parseInt(n);
                expect("{");
                var scope=Set.copyOf(vars.keySet());
                output.append("for(int i=0;i<").append(n).append(";i++){\n");
                vars.put("k",new Value(1,"float(i)"));
                while(!eat("}"))statement();
                // A later iteration can read a value assigned at the end of the previous one.
                for(int pass=1;pass<weight;pass++)for(var assignment:loop)
                    dependencies.put(assignment.target,dependenciesOf(assignment.inputs));
                loop.clear();dependencies.keySet().retainAll(scope);
                vars.keySet().retainAll(scope);writable.retainAll(scope);
                output.append("}\n");
                weight=1;
            }else statement();
        }
        reads.clear();
        Value result=expression(0);
        resultBits=dependenciesOf(reads);
        expect(";");
        require(result.size==4 && pos==tokens.size(),"expected final vec4");
        output.append("return ").append(result.code).append(";\n}");
    }
    private void require(boolean ok,String message){
        if(!ok)throw new IllegalArgumentException("RFX line "+(lines.isEmpty()?1:lines.get(Math.min(pos,lines.size()-1)))+" "+message);
    }
    private String peek(){return pos<tokens.size()?tokens.get(pos):"";}
    private String next(){require(pos<tokens.size(),"unexpected end");return tokens.get(pos++);}
    private boolean eat(String token){if(!token.equals(peek()))return false;pos++;return true;}
    private void expect(String token){require(eat(token),"expected "+token);}
    private void statement(){
        int type=TYPES.indexOf(peek());
        if(type>0)next();
        String id=next(),op=next();
        boolean declaration=type>0;
        if(declaration){
            require(op.equals("=") && id.matches("[a-zA-Z][a-zA-Z0-9_]{0,31}") && !vars.containsKey(id)
                && !TYPES.contains(id) && !Set.of("return","repeat").contains(id) && ++count<=128,"invalid declaration "+id);
        }else require(writable.contains(id) && Set.of("=","+=","-=","*=","/=").contains(op),"invalid assignment "+id);
        reads.clear();
        Value rhs=expression(0);
        if(!op.equals("="))reads.add(id);
        dependencies.put(id,dependenciesOf(reads));
        if(weight>1)loop.add(new Assignment(id,Set.copyOf(reads)));
        expect(";");
        if(declaration){
            vars.put(id,new Value(type,"v"+count));writable.add(id);
            output.append(TYPES.get(type)).append(' ');
        }
        Value target=vars.get(id);
        require(target.size==rhs.size || !op.equals("=") && rhs.size==1,"assignment size "+id);
        output.append(target.code).append(op).append(rhs.code).append(";\n");
    }
    private Value expression(int min){
        require(++depth<=32,"expression depth");
        String token=next();
        Value left;
        if(token.equals("-")){
            Value value=expression(3);
            left=new Value(value.size,"(-"+value.code+")");
        }else if(token.equals("(")){
            left=expression(0);expect(")");
        }else if(Character.isDigit(token.charAt(0)) || token.startsWith(".")){
            require(token.length()<=16 && Double.parseDouble(token)<=1000000,"number range");
            left=new Value(1,Double.toString(Double.parseDouble(token)));
        }else if(eat("(")){
            List<Value> args=new ArrayList<>();
            do{require(args.size()<4,"argument count");args.add(expression(0));}while(eat(","));
            expect(")");
            left=call(token,args);
        }else{
            reads.add(token);referenced.add(token);
            left=vars.get(token);require(left!=null,"unknown variable "+token);
        }
        if(eat(".")){
            String fields=next();
            String alphabet="xyzw".substring(0,left.size);
            require(left.size>1 && fields.matches("[xyzw]{1,4}") && fields.chars().allMatch(ch->alphabet.indexOf(ch)>=0),"swizzle");
            left=new Value(fields.length(),"("+left.code+")."+fields);
        }
        while(true){
            int precedence=switch(peek()){case "+","-"->1;case "*","/"->2;default->-1;};
            if(precedence<min)break;
            String op=next();
            Value right=expression(precedence+1);
            require(left.size==right.size || left.size==1 || right.size==1,"vector size");
            left=new Value(Math.max(left.size,right.size),"("+left.code+" "+op+" "+right.code+")");
            charge(1);
        }
        depth--;
        return left;
    }
    private void charge(int units){cost+=units*weight;require(cost<=1600,"operation budget");}
    private Value call(String fn,List<Value> args){
        int n=args.size(),a=args.getFirst().size,b=n>1?args.get(1).size:0,c=n>2?args.get(2).size:0;
        int result=a;
        boolean valid;
        switch(fn){
            case "vec2","vec3","vec4" -> {
                result=TYPES.indexOf(fn);
                valid=n==1 && a==1 || args.stream().mapToInt(Value::size).sum()==result;
            }
            case "sin","cos","sqrt","exp","abs","floor","ceil","fract","sign" -> valid=n==1;
            case "length" -> {valid=n==1;result=1;}
            case "dot" -> {valid=n==2 && a==b;result=1;}
            case "atan" -> valid=n==1 || n==2 && a==b;
            case "pow" -> valid=n==2 && a==b;
            case "min","max","mod","step" -> {
                valid=n==2 && (a==b || (fn.equals("step")?a:b)==1);result=Math.max(a,b);
            }
            case "mix" -> valid=n==3 && a==b && (c==1 || c==a);
            case "clamp" -> valid=n==3 && b==c && (b==1 || b==a);
            case "smoothstep" -> {valid=n==3 && a==b && (a==1 || a==c);result=c;}
            case "hash","noise","cloud" -> {valid=n==1 && a==2;result=1;}
            case "zig" -> valid=n==1 && a==1;
            case "stars" -> {valid=n==3 && a==2 && b==1 && c==1;result=1;}
            case "tex" -> {valid=texture && n==1 && a==2;result=4;}
            default -> throw new IllegalArgumentException("Unknown RFX function "+fn);
        }
        require(valid,"arguments for "+fn);
        charge(switch(fn){case "cloud"->64;case "stars","noise"->16;case "zig","tex"->8;default->2;});
        String start=fn.equals("tex")?"texture(MaterialTexture,":fn+"(";
        return new Value(result,start+String.join(",",args.stream().map(Value::code).toList())+")");
    }
}
