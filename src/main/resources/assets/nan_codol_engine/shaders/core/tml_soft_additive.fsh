#version 150

uniform sampler2D Sampler0;
uniform vec4 ColorModulator;
uniform float GameTime;

in vec3 viewPos;
in vec3 viewNormal;
in vec4 vertexColor;
in vec2 texCoord0;

out vec4 fragColor;

void main() {
    vec4 tex = texture(Sampler0, texCoord0);
    float ndotv = abs(dot(normalize(viewNormal), normalize(-viewPos)));
    // Soft grazing-angle fade so angled holo/HUD sight plates stay visible
    float edgeFade = smoothstep(0.03, 0.28, ndotv);
    // Subtle ioq3-style animated plasma shimmer
    float shimmer = 0.85 + 0.15 * sin(GameTime * 1600.0 + texCoord0.x * 48.0 + texCoord0.y * 32.0);
    float outAlpha = tex.a * vertexColor.a * ColorModulator.a * edgeFade;
    if (outAlpha < 0.004) {
        discard;
    }
    fragColor = vec4(tex.rgb * vertexColor.rgb * ColorModulator.rgb * shimmer, outAlpha);
}
