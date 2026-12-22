#version 150
in vec3 Position;
in vec4 Color;
in vec2 UV0;
in ivec2 UV2;
uniform mat4 ModelViewMat;
uniform mat4 ProjMat;
out vec2 plane;
flat out vec4 tint;
flat out float seconds;
void main(){
    gl_Position=ProjMat*ModelViewMat*vec4(Position,1.0);
    plane=UV0;
    tint=Color;
    seconds=float(UV2.y)+float(UV2.x)*0.001;
}
