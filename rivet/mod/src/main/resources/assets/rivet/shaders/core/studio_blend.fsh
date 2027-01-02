#version 150
uniform sampler2D Base;
uniform sampler2D Layer;
uniform float Mode;
out vec4 fragColor;
void main(){
    ivec2 pixel=ivec2(gl_FragCoord.xy);
    vec4 background=texelFetch(Base,pixel,0);
    vec4 source=texelFetch(Layer,pixel,0);
    vec3 b=background.rgb;
    vec3 s=clamp(source.rgb/max(source.a,0.00001),0.0,1.0);
    vec3 value=s;
    if(Mode<1.5)value=min(vec3(1.0),b+s);
    else if(Mode<2.5)value=b+s-b*s;
    else if(Mode<3.5)value=b*s;
    else value=mix(2.0*b*s,1.0-2.0*(1.0-b)*(1.0-s),step(vec3(0.5),b));
    fragColor=vec4(mix(b,value,source.a),background.a);
}
