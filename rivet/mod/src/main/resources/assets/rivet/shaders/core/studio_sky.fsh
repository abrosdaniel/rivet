#version 150
in vec2 plane;
flat in vec4 tint;
flat in float seconds;
uniform vec4 ColorModulator;
out vec4 fragColor;

float hash(vec2 p){
    vec3 n=fract(p.xyx*vec3(.1031,.1030,.0973));
    n+=dot(n,n.yzx+33.33);
    return fract((n.x+n.y)*n.z);
}
float noise(vec2 p){
    vec2 i=floor(p),f=fract(p);
    f=f*f*(3.0-2.0*f);
    return mix(mix(hash(i),hash(i+vec2(1,0)),f.x),
               mix(hash(i+vec2(0,1)),hash(i+vec2(1)),f.x),f.y);
}
float cloud(vec2 p){
    mat2 turn=mat2(1.63,1.21,-1.21,1.63);
    float n=.54*noise(p);
    p=turn*p;
    n+=.27*noise(p);
    p=turn*p;
    return n+.13*noise(p)+.06*noise(turn*p);
}
float zig(float y){
    float cell=floor(y);
    return mix(hash(vec2(cell,18)),hash(vec2(cell+1.0,18)),fract(y))-.5;
}
float stars(vec2 p,float t,float pixel){
    vec2 id=floor(p);
    float h=hash(id);
    vec2 q=fract(p)-.15-.7*vec2(hash(id+23.4),hash(id+73.2));
    float size=.028+.05*h;
    float point=1.0-smoothstep(size*.1,size+pixel,length(q));
    return point*smoothstep(.72,.99,h)*(.66+.34*sin(t*2.7+91.0*h));
}
// RFX
void main(){
    float pixel=clamp(fwidth(plane.x),.0005,.08);
    vec4 result=effect(plane,seconds,tint.rgb,pixel);
    fragColor=vec4(clamp(result.rgb,0.0,1.0),clamp(result.a,0.0,1.0)*tint.a)*ColorModulator;
}
