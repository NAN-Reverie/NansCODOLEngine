#version 150

uniform sampler2D Sampler0;
uniform vec4 ColorModulator;
uniform float GameTime;
uniform float FxGlowBoost;

in vec4 vertexColor;
in vec2 texCoord0;

out vec4 fragColor;

void main() {
    vec4 tex = texture(Sampler0, texCoord0);
    float peak = max(tex.r, max(tex.g, tex.b));
    float lumaAlpha = max(tex.a * peak, peak);
    float alpha = clamp(lumaAlpha, 0.0, 1.0) * vertexColor.a * ColorModulator.a;
    if (alpha < 0.008) {
        discard;
    }
    vec3 rgb = tex.rgb * vertexColor.rgb * ColorModulator.rgb * FxGlowBoost;
    fragColor = vec4(rgb, alpha);
}
