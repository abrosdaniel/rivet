#version 150
uniform sampler2D FrameTexture;
uniform float Effect;
uniform float Progress;
uniform float HasFrame;
uniform vec4 Control;
uniform vec4 Region;
const float TAU=6.28318530718;
uniform float Aspect;
in vec2 plane;
flat in vec4 tint;
flat in float seconds;
out vec4 fragColor;

float hash(vec2 p){
    vec3 a=fract(vec3(p.xyx)*vec3(.1031,.1030,.0973));
    a+=dot(a,a.yzx+33.33);
    return fract((a.x+a.y)*a.z);
}
float noise(vec2 p){
    vec2 i=floor(p),u=fract(p);
    u=u*u*(3.0-2.0*u);
    return mix(mix(hash(i),hash(i+vec2(1,0)),u.x),
               mix(hash(i+vec2(0,1)),hash(i+1.0),u.x),u.y);
}
// Translate the noise field upwards. A periodic lattice keeps the six-second seam continuous.
float rising(vec2 p,float rate){
    p.y+=seconds*rate;
    vec2 i=floor(p),u=fract(p);
    u=u*u*(3.0-2.0*u);
    vec2 a=vec2(i.x,mod(i.y,6.0*rate));
    vec2 b=vec2(i.x,mod(i.y+1.0,6.0*rate));
    return mix(mix(hash(a),hash(a+vec2(1,0)),u.x),mix(hash(b),hash(b+vec2(1,0)),u.x),u.y);
}
vec4 fire(vec2 uv){
    vec2 d=min(uv,1.0-uv);
    float side=d.x*Aspect;
    float edge=min(side,min(uv.y*1.6,(1.0-uv.y)*.65));
    edge*=100.0/Control.x;
    if(edge>.44)discard;
    vec2 p=uv*vec2(Aspect,1.0);
    float t=seconds*1.04719755;
    float warp=rising(p*vec2(7,4),2.0)-.5;
    float curl=rising(p*vec2(24,12)+warp,5.0)-.5;
    p.x+=.077*warp+.023*curl+.009*sin(28.0*p.y+5.0*t);
    p.y+=.028*curl+.044*warp;
    float flame=.53*rising(p*vec2(15,5),3.0)+.29*rising(p*vec2(31,11),6.0)
               +.13*rising(p*vec2(63,23),10.0)+.05*rising(p*vec2(129,51),15.0);
    float f=flame-.215-edge*2.65+.12*warp+.11*curl;
    float halo=exp(-edge*10.0)*(.62+.38*flame);
    vec3 rgb=mix(vec3(.82,.085,.007),vec3(1,.29,.012),smoothstep(-.05,.15,f));
    rgb=mix(rgb,vec3(1,.72,.08),smoothstep(.12,.33,f));
    rgb=mix(rgb,vec3(1,.98,.69),smoothstep(.31,.58,f));
    float opacity=max(halo*.52,smoothstep(-.045,.10,f)*.98);
    float rim=1.0-smoothstep(.002,.027,abs(f-.105));
    rgb+=vec3(.18,.12,.038)*rim;
    // Scorched outer rim breaks up into bright fissures.
    float crust=1.0-smoothstep(.0,.046,edge+.07*(curl+.2*warp));
    rgb=mix(rgb,vec3(.13,.027,.014),crust*.91);
    opacity=max(opacity,crust);
    // Small tapered embers drift in front of the flame and extinguish in the air.
    for(int i=0;i<2;i++){
        float k=float(i);
        vec2 cell=uv*vec2(Aspect*(18.0+9.0*k),9.0+7.0*k);
        cell.x+=.42*sin(uv.y*13.0+3.0*t+k*4.2);
        cell.y+=hash(vec2(floor(cell.x),k))*3.0;
        cell.y+=seconds*(2.0+k*3.0);
        vec2 id=floor(cell);
        id.y=mod(id.y,6.0*(2.0+k*3.0));
        float r=hash(id);
        vec2 v=fract(cell)-vec2(.16+.68*hash(id+18.0),.15+.70*hash(id+91.0));
        v.x+=v.y*.23;
        float radius=length(v*vec2(1,.52));
        float ember=(1.0-smoothstep(.004,.016+.033*hash(id+44.0),radius))*step(1.0-.004*Control.y,r)
            *(.72+.28*sin(5.0*t+91.0*r))*(1.0-smoothstep(.13,.38,edge));
        rgb=mix(rgb,vec3(1,.77,.24),ember);
        opacity=max(opacity,ember);
    }
    return vec4(mix(rgb*tint.rgb/vec3(1,.451,.059),rgb,smoothstep(.32,.65,f)),opacity);
}
vec4 grain(){
    vec2 pixel=floor(gl_FragCoord.xy/Control.x);
    vec2 offset=vec2(13,17)*floor(seconds*Control.y);
    float fine=hash(pixel+offset)+hash(pixel.yx-offset+37.0)-1.0;
    float cloud=noise(pixel*.53+offset)-.5;
    float value=.089*fine+.044*cloud;
    return vec4(vec3(step(0.0,value)),abs(value));
}
vec4 glitch(vec2 uv){
    float frame=floor(seconds*Control.z);
    float burst=hash(vec2(floor(frame/4.0),17.0));
    float row=floor(uv.y*27.0);
    float band=hash(vec2(row,frame));
    float line=hash(vec2(floor(uv.y*155.0),frame));
    float tear=step(.79,band)+step(.945,line)*.52;
    float power=.34+.66*smoothstep(.27,.75,burst);
    float shift=(hash(vec2(frame,row+3.0))-.5)*tear*.19*power*Control.x;
    float scan=step(.73,fract(gl_FragCoord.y*.33333));
    float snow=hash(floor(gl_FragCoord.xy*vec2(.27,.7))+frame);
    float block=step(.78,hash(vec2(floor(uv.x*9.0),row+frame*31.0)));
    vec3 accent=mix(vec3(.04,.91,1),vec3(1,.06,.36),step(.51,line));
    if(HasFrame<.5)return vec4(accent,tear*(.38+.45*block));
    vec2 size=vec2(textureSize(FrameTexture,0));
    vec2 pos=gl_FragCoord.xy/size;
    float split=(.0015+.011*tear)*power*Control.y;
    float delta=clamp(shift,-uv.x+.002,1.0-uv.x-.002);
    pos.x=clamp(pos.x+delta,split,1.0-split);
    vec3 rgb=vec3(texture(FrameTexture,pos+vec2(split,0)).r,texture(FrameTexture,pos).g,
                  texture(FrameTexture,pos-vec2(split,0)).b);
    rgb*=1.0-.12*scan;
    rgb+=power*tear*((snow-.5)*.24+block*.19*accent);
    return vec4(rgb,clamp(.24*power+tear,.0,1.0));
}
// Coordinates for reads are relative to the composed viewport. Thumbnails use a small procedural landscape.
vec3 scene(vec2 uv){
    uv=clamp(uv,vec2(.0001),vec2(.9999));
    if(HasFrame<.5){
        vec3 sky=mix(vec3(.21,.41,.69),vec3(1,.83,.5),uv.y);
        if(uv.y>.63+.14*sin(uv.x*9.0))return vec3(.08,.2,.24);
        return mix(sky,vec3(1),1.0-smoothstep(.08,.11,length(uv-vec2(.66,.34))));
    }
    vec2 p=Region.xy+uv*Region.zw;
    return texture(FrameTexture,vec2(p.x,1.0-p.y)).rgb;
}
vec2 screenUV(){
    if(HasFrame<.5)return plane;
    vec2 p=gl_FragCoord.xy/vec2(textureSize(FrameTexture,0));
    return (vec2(p.x,1.0-p.y)-Region.xy)/Region.zw;
}
float luma(vec3 c){return dot(c,vec3(.2126,.7152,.0722));}
vec2 aspect(){return vec2(Aspect,1);}
vec2 direction(float degrees){float a=radians(degrees);return vec2(cos(a),sin(a));}
vec2 rotate2(vec2 p,float a){return mat2(cos(a),sin(a),-sin(a),cos(a))*p;}
float bell(float x){return exp(-x*x);}
float vignette(vec2 uv,float radius,float feather){
    return smoothstep(radius,radius+max(.005,feather),length(uv*2.0-1.0));
}
// Golden angle disk with per-pixel rotation to avoid fixed rings around highlights.
vec3 disk(vec2 uv,float radius,float threshold){
    vec3 sum=vec3(0);
    vec2 v=direction(360.0*hash(floor(gl_FragCoord.xy)));
    for(int i=0;i<20;i++){
        vec3 c=scene(uv+v*sqrt((float(i)+.5)/20.0)*radius*.001/aspect());
        sum+=c*smoothstep(threshold-.12,threshold+.12,luma(c));
        v=mat2(-.73737,.67549,-.67549,-.73737)*v;
    }
    return sum*.05;
}
vec3 channels(vec2 p,vec2 d){
    return vec3(scene(p+d).r,scene(p).g,scene(p-d).b);
}
vec4 lightLeak(vec2 uv,vec2 origin,float size){
    vec2 p=(uv-origin)*aspect()/size;
    float core=exp(-length(p)*14.0)+.7*exp(-dot(p,p)*9.0);
    float beam=.45*exp(-abs(p.y)*105.0-abs(p.x)*1.6);
    vec3 c=tint.rgb*(core+beam);
    for(int i=1;i<=5;i++){
        float k=float(i);
        float d=length((uv-mix(origin,vec2(.5),.44*k))*aspect())/size;
        float r=.035+.17*hash(vec2(k,7));
        float a=.15*(1.0-smoothstep(r*.72,r,d))+.18*bell((d-r)*180.0);
        c+=mix(tint.bgr,tint.rgb,fract(k*.64))*a;
    }
    float a=max(c.r,max(c.g,c.b));
    return vec4(c/max(.001,a),min(a,1.0));
}
// Multiple depth planes. Each plane advances an integral number of cells per loop.
vec4 particles(vec2 uv,int mode,float density,float wind){
    float t=seconds/6.0;
    float amount=0.0;
    for(int i=0;i<3;i++){
        float z=float(i),scale=11.0+9.0*z;
        vec2 p=uv*aspect()*scale;
        float rate=mode==29?17.0:mode==26?9.0:mode==30?6.0:3.0;
        float turns=rate+z*2.0;
        float signY=mode==29 || mode==30 || mode==25?1.0:-1.0;
        p.x-=wind*.01*p.y*.45*signY+.32*sin(4.0*uv.y+TAU*t+z);
        p.y+=t*turns*signY;
        vec2 id=floor(p);id.y=mod(id.y,turns);
        float seed=hash(id+z*15.0);
        vec2 v=fract(p)-(.16+.68*vec2(hash(id+4.0),hash(id+13.0)));
        v.x+=.085*sin(TAU*(t+seed));
        if(mode==29)v.x+=.2*v.y;
        float d=length(v*vec2(1,mode==29?.29:1.0));
        float r=(.024+.04*hash(id+27.0))*(mode==30?1.75:1.0);
        float a=1.0-smoothstep(.1*r,r,d);
        if(mode==30)a=bell((d-r)*95.0)*(.52-.3*sign(v.y))+.18*bell(d/r);
        if(mode==25 || mode==29)a+=.35*bell(d/(r*1.6));
        amount+=a*step(1.0-density*.006,seed)*(.7+.3*sin(TAU*(2.0*t+seed)))/(1.0+.45*z);
    }
    return vec4(tint.rgb,min(1.0,amount));
}
vec4 rain(vec2 p,vec2 uv){
    vec2 delta=vec2(0);float shine=0;
    for(int i=0;i<2;i++){
        float z=float(i);
        vec2 q=uv*aspect()*(8.0+z*8.0);
        q.y+=hash(vec2(floor(q.x),z))*6.0;
        q.y-=seconds*(.5+z*.5);
        vec2 cell=floor(q);cell.y=mod(cell.y,3.0+3.0*z);
        float seed=hash(cell);
        vec2 v=fract(q)-vec2(.25+.5*hash(cell+4.0),.55);
        v.x+=.047*sin(7.0*v.y+TAU*seconds/6.0+seed*9.0);
        float r=.04+.13*hash(cell+9.0);
        float d=length(v*vec2(1,.81))/r;
        float hit=step(1.0-Control.x*.008,seed);
        float body=(1.0-smoothstep(.83,1.0,d))*hit;
        float trail=bell(v.x*50.0)*smoothstep(-.5,-.15,v.y)*(1.0-smoothstep(-.1,0.0,v.y))*hit;
        delta+=v*(body+.18*trail)*.4;
        shine+=body*(.68*bell(length(v/r+vec2(.28,.51))*6.0)-.16*v.y/r)+.055*trail;
    }
    return vec4(scene(p-delta*Control.y/aspect())+shine,1);
}
vec4 frost(vec2 uv){
    vec2 p=uv*aspect();
    float edge=min(min(uv.x,1.0-uv.x)*Aspect,min(uv.y,1.0-uv.y));
    vec2 q=p*24.0+noise(p*10.0)*.6;
    float first=4.0,second=4.0;
    for(int i=-1;i<=1;i++)for(int j=-1;j<=1;j++){
        vec2 o=vec2(i,j),id=floor(q)+o;
        vec2 d=o+vec2(hash(id),hash(id+15.0))-fract(q);
        float r=dot(d,d);
        second=min(second,max(first,r));first=min(first,r);
    }
    float ridge=exp(-32.0*(second-first));
    float reach=.005*Control.x*smoothstep(.0,.68,Progress);
    float thickness=1.0-smoothstep(.0,.16,edge-reach+.15*noise(p*15.0)+.03*noise(p*95.0));
    return vec4(mix(tint.rgb,vec3(1),ridge),thickness*(.54+.33*ridge+.12*hash(gl_FragCoord.xy)));
}
vec4 transition(int m,vec2 uv,vec2 p){
    float phase=1.0-abs(2.0*Progress-1.0);
    vec3 ink=tint.rgb;
    if(m==37){
        if(HasFrame<.5)return vec4(ink,smoothstep(.0,1.0,phase));
        float mixTime=clamp((Progress-.5)*200.0/Control.x,0.0,1.0);
        return vec4(mix(scene(p),ink,.075*phase),step(.5,Progress)*(1.0-smoothstep(0.0,1.0,mixTime)));
    }
    if(m==38)return vec4(mix(disk(p,Control.x*phase,-1.0),ink,smoothstep(.65,1.0,phase)),1);
    if(m==45){
        float size=mix(1.0,Control.x,phase*phase);
        vec2 cells=aspect()*800.0/size;
        return vec4(mix(scene((floor(p*cells)+.5)/cells),ink,smoothstep(.83,1.0,phase)),1);
    }
    float mask=0.0,soft=.015;
    vec2 center=Control.xy*.01;
    if(m==39 || m==42){
        float r=length((uv-center)*aspect())/length(max(center,1.0-center)*aspect());
        if(m==39){mask=1.0-r;soft=.005+.01*Control.z;}
        else mask=.78*r+.15*noise(uv*9.0)+.055*noise(uv*32.0)+.015*noise(uv*96.0);
    }else if(m==40){
        vec2 id=floor(uv*aspect()*800.0/Control.x);
        mask=.58*hash(id)+.42*uv.x;
        ink+=vec3(.75,.55,.37)*bell((mask-phase)*17.0);
    }else if(m==41){
        vec2 dir=direction(Control.x);
        mask=.5+.68*dot(uv-.5,dir)/(abs(dir.x)+abs(dir.y))+.21*(noise(uv*10.0)-.5)+.1*(noise(uv*44.0)-.5);
        ink=mix(vec3(.035,.013,.008),ink+vec3(.28,.18,.02),bell((mask-phase)*19.0));
        soft=.06;
    }else{
        mask=m==43?uv.x:uv.y;
        if(Control.y>.5)mask=1.0-mask;
        if(Progress>.5)mask=1.0-mask;
        soft=.002+Control.x*.01;
    }
    float edge=mix(-soft,1.0+soft,phase);
    return vec4(ink,smoothstep(mask-soft,mask+soft,edge));
}
vec4 renderEffect(int m,vec2 uv){
    vec2 p=screenUV(),q=uv-.5;
    float t=seconds*TAU/6.0;
    vec4 k=Control;
    vec3 ink=tint.rgb;
    if(m==1)return fire(uv);
    if(m==2)return grain();
    if(m==3)return glitch(uv);
    if(m==4)return vec4(ink,1);
    if(m==5)return vec4(ink,.91*vignette(uv,k.x*.01,k.y*.01));
    if(m==6 || m==25 || m==26 || m==29)return particles(uv,m,k.x,k.y);
    if(m==7){
        float light=bell(length((uv-k.xy*.01)*aspect())*2.7);
        return vec4(mix(ink,vec3(1,.97,.85),light),.12+.35*vignette(uv,.32,.81)+.38*light);
    }
    if(m==8){
        float opening=clamp((abs(2.0*Progress-1.0)-k.x*.01)/(1.0-k.x*.01),0.0,1.0);
        float lid=smoothstep(.0,1.0,opening)*(.66-.55*q.x*q.x);
        return vec4(ink,smoothstep(lid-.006,lid+.002,abs(q.y)));
    }
    if(m==9){
        vec2 d=(uv-k.zw*.01)*aspect();
        float theta=(atan(d.y,d.x)/TAU+.5)*k.x;
        float id=floor(theta),seed=hash(vec2(id,3));
        float r=length(d),a=fract(seed+seconds*(1.0+floor(3.0*seed)));
        float w=abs(fract(theta)-.5);
        float streak=(1.0-smoothstep(.0,.18*seed+.015,w))*smoothstep(.0,.3,r-.12-.45*a);
        return vec4(ink,streak*sin(3.141593*a));
    }
    if(m==10){
        float b=fract(seconds*k.x/60.0);
        float beat=bell((b-.24)*16.0)+.7*bell((b-.46)*18.0);
        return vec4(ink,(.29+.61*beat)*vignette(uv,.56-.31*beat,.64)+.09*beat);
    }
    if(m==11){
        float bar=k.x*.01*smoothstep(.0,.01*k.y,min(Progress,1.0-Progress));
        return vec4(ink,1.0-smoothstep(bar-.001,bar+.001,min(uv.y,1.0-uv.y)));
    }
    if(m==12)return vec4(disk(p,k.x,-1.0),1);
    if(m==13)return lightLeak(uv,k.xy*.01,k.z*.01);
    if(m==14 || m==15){
        vec3 c=scene(p);
        c=mix(vec3(luma(c)),c,m==15?.0:k.y*.01);
        c=(c-.5)*((m==15?k.x:k.z)*.01)+.5;
        if(m==14)c+=vec3(.22,.038,-.22)*k.x*.01+k.w*.01;
        return vec4(c,1);
    }
    if(m==16){
        float frame=floor(seconds*18.0);
        vec2 jitter=vec2(hash(vec2(frame,0)),hash(vec2(frame,1)))-.5;
        float gray=luma(scene(p+jitter*.004));
        float lane=floor(uv.x*12.0);
        float seed=hash(vec2(lane,floor(frame*.16)));
        float scratch=step(1.0-k.x*.006,seed)*bell((fract(uv.x*12.0)-seed+.07*sin(t*4.0))*115.0);
        float dust=step(.994,hash(floor(uv*230.0)+frame));
        return vec4((.13+.84*gray)*ink*(1.0-.54*vignette(uv,.44,.86)+jitter.x*k.y*.006)
            +scratch*.43-dust*.21+.08*(hash(gl_FragCoord.xy+frame)-.5),1);
    }
    if(m==17){
        vec3 c=scene(p);
        return vec4(c+(1.0-c)*disk(p,k.y,k.x*.01)*k.z,1);
    }
    if(m==18){
        vec2 path=vec2(cos(t),sin(t))*(k.y*6.0/TAU);
        vec2 offset=vec2(noise(path+17.0),noise(path+52.0))-.5;
        offset=rotate2(offset*vec2(1,.54),radians(k.z));
        return vec4(scene(.5+(p-.5)*(1.0-.012*k.x)+offset*k.x*.01),1);
    }
    if(m==19 || m==20 || m==36){
        vec2 d=(uv-k.xy*.01)*aspect();
        float r=max(length(d),.0001);
        if(m==19){
            float wave=(r-Progress*length(aspect()))/(k.z*.01);
            float strength=bell(wave*1.65);
            return vec4(scene(p+d/r/aspect()*k.w*.01*sin(wave*4.0)*strength)+.14*strength,1);
        }
        if(m==20){
            vec3 c=vec3(0);
            for(int i=0;i<16;i++)c+=scene(p-d/aspect()*k.z*.01*float(i)/15.0);
            return vec4(c/16.0,1);
        }
        float weight=1.0-smoothstep(.0,k.w*.01,r);
        float angle=k.z*weight*sin(Progress*3.141593);
        vec2 warp=rotate2(d,angle)-d;
        float helix=.5+.5*sin(37.0*r+3.0*atan(d.y,d.x)-t*5.0+angle);
        return vec4(scene(p+warp/aspect())+ink*weight*(.11+.42*pow(helix,5.0)),1);
    }
    if(m==21){
        vec2 w=sin(uv.yx*k.y*TAU+vec2(2,-3)*t+cos(uv*12.0+t));
        return vec4(scene(p+w*k.x*.01/aspect()),1);
    }
    if(m==22)return vec4(channels(p,rotate2(q,radians(k.y))*dot(q,q)*.005*k.x),1);
    if(m==23){
        float flash=pow(1.0-Progress,2.0);
        return vec4(mix(disk(p,k.y*flash,-1.0),ink,clamp(flash*k.x,0.0,1.0)),1);
    }
    if(m==24){
        vec2 a=uv*aspect()*3.7;
        vec2 drift=vec2(k.y*.024*cos(t),.45*sin(t));
        float f=.52*noise(a+drift)+.32*noise(a*2.6+drift*1.3)+.16*noise(a*6.7+drift*2.0);
        return vec4(ink,clamp((f*.88+.55*uv.y)*k.x*.01,0.0,1.0));
    }
    if(m==27)return rain(p,uv);
    if(m==28)return frost(uv);
    if(m==30){
        vec2 waves=vec2(sin(29.0*uv.y+3.0*t),cos(19.0*uv.x-2.0*t));
        vec3 c=scene(p+waves*k.x*.006);
        float shafts=pow(noise(vec2(uv.x*19.0+uv.y*4.0+sin(t),2.0)),4.0)*(1.0-uv.y);
        vec4 bubbles=particles(uv,30,k.y,12.0);
        return vec4(c*mix(vec3(1),ink,.68)+ink*(.19+.44*shafts)+bubbles.a*.6,1);
    }
    if(m==31){
        float f=smoothstep(.0,1.0-.01*k.y,Progress);
        return vec4(disk(p,k.x*f,-1.0)*(1.0-vignette(uv,1.55-1.78*f,.22)),1);
    }
    if(m==32){
        vec2 a=rotate2((p-.5)*aspect(),k.x*.015*sin(t*2.0));
        return vec4(scene(.5+a/aspect()*(1.0-.006*k.x*(1.2+sin(t*3.0)))+.001*k.x*vec2(sin(t),cos(2.0*t))),1);
    }
    if(m==33){
        vec3 c=disk(p,k.x,-1.0);
        c=mix(vec3(luma(c)),c,k.y*.01);
        return vec4(.76*c+.26*ink+ink*.23*bell(length(uv-vec2(.18,.24))*3.0),1);
    }
    if(m==34){
        float row=floor(uv.y*230.0);
        float tracking=bell((fract(uv.y+seconds*.5)-.5)*24.0);
        float n=hash(vec2(row,floor(seconds*25.0)))-.5;
        p.x+=k.x*(.004+.08*tracking)*n;
        vec3 c=channels(p,vec2(k.y*.001,0));
        c=c*.89+.04+.06*sin(uv.y*1240.0)+(hash(gl_FragCoord.xy+floor(seconds*25.0))-.5)*k.z*(.1+.36*tracking);
        return vec4(c,1);
    }
    if(m==35){
        vec2 d=vec2(cos(2.0*t+uv.y*5.0),sin(t+uv.x*4.0))*k.x*.034;
        return vec4(scene(p)*.4+scene(p+d)*vec3(.6,.11,.48)+scene(p-d)*vec3(.13,.5,.26),1);
    }
    return transition(m,uv,p);
}
void main(){
    fragColor=renderEffect(int(Effect+.5),plane);
    fragColor.a*=tint.a;
}
