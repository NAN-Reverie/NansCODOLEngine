#version 150

uniform vec4 ColorModulator;
uniform float GameTime;

in vec3 viewPos;
in vec3 viewNormal;
in vec4 vertexColor;
in vec2 texCoord0;

out vec4 fragColor;

float hash11(float p) {
    p = fract(p * 0.1031);
    p *= p + 33.33;
    p *= p + p;
    return fract(p);
}

float noise1(float x) {
    float i = floor(x);
    float f = fract(x);
    float u = f * f * (3.0 - 2.0 * f);
    return mix(hash11(i), hash11(i + 1.0), u);
}

float fbm2(float x) {
    float v = 0.0;
    v += 0.65 * (noise1(x) * 2.0 - 1.0);
    v += 0.35 * (noise1(x * 2.7 + 13.7) * 2.0 - 1.0);
    return v;
}

void main() {
    float u = clamp(texCoord0.x, 0.0, 1.0);
    float v = texCoord0.y * 2.0 - 1.0;

    float t = GameTime * 1200.0 + vertexColor.r * 17.3;
    float crackle = floor(t * 2.2) * 0.37;
    float anchor = sin(u * 3.14159265);

    // Two domain-warped high-voltage discharge curves anchored at u=0 and u=1
    float w1 = (fbm2(u * 6.5 - t * 1.4 + crackle) * 0.58
              + fbm2(u * 15.0 + t * 2.8) * 0.22) * anchor;
    float w2 = (fbm2(u * 8.0 + t * 1.8 - crackle * 1.7 + 7.1) * 0.50
              + fbm2(u * 19.0 - t * 3.1 + 3.3) * 0.18) * anchor;

    float d1 = abs(v - w1);
    float d2 = abs(v - w2);

    float core = exp(-d1 * 32.0) + 0.70 * exp(-d2 * 40.0);
    float glow = exp(-d1 * 6.0) * 0.55 + exp(-d2 * 7.5) * 0.38;

    float endFade = pow(anchor, 1.4);
    float sideFade = smoothstep(1.0, 0.20, abs(v));
    float viewFade = pow(abs(dot(normalize(viewNormal), normalize(-viewPos))), 0.65);

    vec3 col = vec3(0.14, 0.68, 1.0) * glow + vec3(0.86, 0.98, 1.0) * core;
    float alpha = clamp((glow * 0.65 + core) * endFade * sideFade * viewFade * vertexColor.a * ColorModulator.a, 0.0, 1.0);
    if (alpha < 0.005) {
        discard;
    }
    fragColor = vec4(col * ColorModulator.rgb, alpha);
}
