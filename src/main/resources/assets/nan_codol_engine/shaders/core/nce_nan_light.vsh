#version 150

in vec3 Position;
in vec4 Color;
in vec2 UV0;
in ivec2 UV1;
in ivec2 UV2;
in vec3 Normal;

uniform mat4 ModelViewMat;
uniform mat4 ProjMat;

out vec4 vertexColor;
out vec2 texCoord0;
out vec3 fPos;
out vec3 localPos;
out vec3 viewNormal;
out vec2 lightCoord;

void main() {
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);

    vec4 viewPos = ModelViewMat * vec4(Position, 1.0);
    fPos = viewPos.xyz;
    localPos = Position;

    vertexColor = Color;
    texCoord0 = UV0;
    lightCoord = clamp(vec2(UV2) / 240.0, 0.0, 1.0);

    vec3 norm = (ModelViewMat * vec4(Normal, 0.0)).xyz;
    viewNormal = length(norm) > 1.0e-4 ? normalize(norm) : vec3(0.0, 1.0, 0.0);
}
