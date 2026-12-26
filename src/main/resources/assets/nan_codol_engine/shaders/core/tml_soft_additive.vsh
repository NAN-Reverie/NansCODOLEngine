#version 150

in vec3 Position;
in vec4 Color;
in vec2 UV0;
in ivec2 UV1;
in ivec2 UV2;
in vec3 Normal;

uniform mat4 ModelViewMat;
uniform mat4 ProjMat;

out vec3 viewPos;
out vec3 viewNormal;
out vec4 vertexColor;
out vec2 texCoord0;

void main() {
    vec4 mvPos = ModelViewMat * vec4(Position, 1.0);
    gl_Position = ProjMat * mvPos;
    viewPos = mvPos.xyz;
    vec3 n = (ModelViewMat * vec4(Normal, 0.0)).xyz;
    viewNormal = dot(n, n) > 1.0e-8 ? normalize(n) : vec3(0.0, 0.0, 1.0);
    vertexColor = Color;
    texCoord0 = UV0;
}
