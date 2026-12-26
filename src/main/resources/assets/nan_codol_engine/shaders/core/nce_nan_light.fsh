#version 150

uniform sampler2D Sampler0; // Albedo
uniform sampler2D Sampler1; // Normal (_n.png: RG = tangent XY, B = AO)
uniform sampler2D Sampler2; // Specular / Gloss (_s.png: R = smoothness, G = metal)
uniform sampler2D Sampler3; // Flow glow mask (_flow.png: RGB glow on black background)

uniform vec4 ColorModulator;
uniform vec3 Light0_Direction;
uniform vec3 Light1_Direction;
uniform float uTime;
uniform float uYaw;
uniform float uPitch;
uniform float uUseNormal;
uniform float uUseSpec;
uniform float uHasFlow;
uniform vec4 uLightPos0;
uniform vec4 uLightPos1;
uniform vec4 uLightPos2;
uniform vec4 uLightPos3;
uniform vec4 uLightPos4;
uniform vec4 uLightPos5;
uniform vec4 uLightCol0;
uniform vec4 uLightCol1;
uniform vec4 uLightCol2;
uniform vec4 uLightCol3;
uniform vec4 uLightCol4;
uniform vec4 uLightCol5;
uniform vec3 uSkyZenith;
uniform vec3 uSkyHorizon;
uniform vec4 uGroundColor;
uniform float uUseCube;
uniform vec3 uProbePosX;
uniform vec3 uProbeNegX;
uniform vec3 uProbePosY;
uniform vec3 uProbeNegY;
uniform vec3 uProbePosZ;
uniform vec3 uProbeNegZ;

in vec4 vertexColor;
in vec2 texCoord0;
in vec3 fPos;
in vec3 localPos;
in vec3 viewNormal;
in vec2 lightCoord;

out vec4 fragColor;

const float PI = 3.14159265359;

vec3 viewToWorld(vec3 v, float yaw, float pitch) {
    float cp = cos(pitch);
    float sp = sin(pitch);
    vec3 pRot = vec3(v.x, v.y * cp - v.z * sp, v.y * sp + v.z * cp);
    float cy = cos(yaw);
    float sy = sin(yaw);
    return vec3(pRot.x * cy + pRot.z * sy, pRot.y, -pRot.x * sy + pRot.z * cy);
}

float D_GGX(float NdH, float a2) {
    float d = (NdH * a2 - NdH) * NdH + 1.0;
    return a2 / (PI * d * d + 1.0e-5);
}

float Vis_SmithJoint(float NdV, float NdL, float a2) {
    float gV = NdL * sqrt(NdV * (NdV - NdV * a2) + a2);
    float gL = NdV * sqrt(NdL * (NdL - NdL * a2) + a2);
    return 0.5 / max(gV + gL, 1.0e-4);
}

vec3 F_Schlick(float VdH, vec3 f0) {
    return f0 + (1.0 - f0) * pow(clamp(1.0 - VdH, 0.0, 1.0), 5.0);
}

vec2 envBRDFApprox(float roughness, float NdotV) {
    const vec4 c0 = vec4(-1.0, -0.0275, -0.572, 0.022);
    const vec4 c1 = vec4(1.0, 0.0425, 1.04, -0.04);
    vec4 r = roughness * c0 + c1;
    float a004 = min(r.x * r.x, exp2(-9.28 * NdotV)) * r.x + r.y;
    return vec2(-1.04, 1.04) * a004 + r.zw;
}

vec3 gtaoMultiBounce(float visibility, vec3 albedo) {
    vec3 a = 2.0404 * albedo - 0.3324;
    vec3 b = -4.7951 * albedo + 0.6417;
    vec3 c = 2.7552 * albedo + 0.6903;
    return max(vec3(visibility), ((visibility * a + b) * visibility + c) * visibility);
}

float computeSpecularAO_Lagarde(float NdotV, float visibility, float roughness) {
    return clamp(pow(NdotV + visibility, exp2(-16.0 * roughness - 1.0)) - 1.0 + visibility, 0.0, 1.0);
}

vec3 getSpecularDominantDirection(vec3 N, vec3 R, float roughness) {
    float smoothness = clamp(1.0 - roughness, 0.0, 1.0);
    float lerpFactor = smoothness * (sqrt(smoothness) + roughness);
    return normalize(mix(N, R, lerpFactor));
}

vec3 agxFilmic(vec3 col) {
    vec3 c = max(col, vec3(0.0));
    float hiMax = max(c.r, max(c.g, c.b));
    const float GUARD_KNEE = 0.82;
    const float GUARD_CEIL = 1.24;
    if (hiMax <= GUARD_KNEE) {
        return c;
    }
    float gx = (hiMax - GUARD_KNEE) / (GUARD_CEIL - GUARD_KNEE);
    float lim = GUARD_KNEE + (GUARD_CEIL - GUARD_KNEE) * (gx / (1.0 + gx * 0.90));
    float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));
    float desat = smoothstep(0.95, 2.20, hiMax) * 0.30;
    vec3 rolled = mix(c, vec3(luma), desat);
    return rolled * (lim / max(hiMax, 1.0e-5));
}

vec3 evalPointLight(
    vec4 Lpos, vec4 Lcol, vec3 fragPos,
    vec3 n, vec3 V, float NdV,
    vec3 albedo, float metal, float effAlpha2,
    vec3 F0, vec3 energyComp, float darkDielectric
) {
    if (Lcol.a <= 0.005) {
        return vec3(0.0);
    }
    vec3 toL = Lpos.xyz - fragPos;
    float distSq = dot(toL, toL);
    float factor = distSq * Lpos.w;
    if (factor >= 1.0) {
        return vec3(0.0);
    }
    float sf = clamp(1.0 - factor * factor, 0.0, 1.0);
    float atten = (Lcol.a * sf * sf) / (distSq + 0.35);
    vec3 L = toL * inversesqrt(max(distSq, 1.0e-5));
    float NdL = max(dot(n, L), 0.0);
    if (NdL <= 0.0) {
        return vec3(0.0);
    }
    vec3 H = normalize(V + L);
    float NdH = clamp(dot(n, H), 0.0, 1.0);
    float VdH = clamp(dot(V, H), 0.0, 1.0);
    float D = D_GGX(NdH, effAlpha2);
    float Vis = Vis_SmithJoint(NdV, NdL, effAlpha2);
    vec3 F = F_Schlick(VdH, F0);
    vec3 spec = (D * Vis) * F * PI * NdL * energyComp;

    float lLuma = dot(Lcol.rgb, vec3(0.299, 0.587, 0.114));
    vec3 diffLCol = mix(Lcol.rgb, vec3(lLuma), darkDielectric * 0.65);
    vec3 specLCol = mix(Lcol.rgb, vec3(lLuma), darkDielectric * 0.35);
    vec3 kD = (vec3(1.0) - F) * (1.0 - metal) * mix(1.0, 0.45, darkDielectric);
    vec3 diff = kD * albedo * NdL * diffLCol;
    return (diff + spec * specLCol) * atten * 0.85;
}

vec3 sampleAmbientCube(vec3 dir) {
    vec3 d2 = dir * dir;
    return (dir.x >= 0.0 ? uProbePosX : uProbeNegX) * d2.x
         + (dir.y >= 0.0 ? uProbePosY : uProbeNegY) * d2.y
         + (dir.z >= 0.0 ? uProbePosZ : uProbeNegZ) * d2.z;
}

struct DynamicIBL {
    vec3 diffuseIrradiance;
    vec3 specularRadiance;
};

DynamicIBL evaluateDynamicHDR_IBL(
    vec3 N_view, vec3 V_view, float roughness,
    vec2 lightCoords, vec3 mainLightDir_world, float yaw, float pitch
) {
    DynamicIBL result;
    vec3 N_world = viewToWorld(N_view, yaw, pitch);
    vec3 R_view = reflect(-V_view, N_view);
    vec3 R_dom = getSpecularDominantDirection(N_view, R_view, roughness);
    vec3 R_world = viewToWorld(R_dom, yaw, pitch);

    float isDay = smoothstep(0.15, 0.75, lightCoords.y);
    vec3 liveSky = mix(uSkyHorizon, uSkyZenith, clamp(N_world.y * 0.8 + 0.2, 0.0, 1.0));
    vec3 skyColor = mix(vec3(0.04, 0.08, 0.20), mix(vec3(0.55, 0.72, 0.98), max(liveSky, vec3(0.12)), 0.55), isDay);
    vec3 groundColor = max(uGroundColor.rgb, vec3(0.025));
    float groundSpecScale = uGroundColor.a;
    vec3 torchColor = vec3(0.92, 0.78, 0.64) * (pow(lightCoords.x, 2.0) * 0.24);

    float upFactor = clamp(N_world.y * 0.5 + 0.5, 0.0, 1.0);
    vec3 shEnvironment = mix(groundColor, skyColor, upFactor);

    float upFactorR = clamp(R_world.y * 0.5 + 0.5, 0.0, 1.0);
    vec3 groundSpec = groundColor * groundSpecScale;
    vec3 skySpec = mix(uSkyHorizon, uSkyZenith, clamp(R_world.y * 0.9 + 0.1, 0.0, 1.0));
    skySpec = mix(vec3(0.05, 0.09, 0.22), mix(skyColor * 1.25, max(skySpec, vec3(0.14)) * 1.25, 0.55), isDay);
    vec3 rawEnvSpecular = mix(groundSpec, skySpec, pow(upFactorR, 1.0 / (roughness * 3.0 + 0.5)));

    if (uUseCube > 0.5) {
        vec3 cubeDiff = sampleAmbientCube(N_view);
        vec3 cubeSpec = sampleAmbientCube(R_dom);
        shEnvironment = mix(shEnvironment, cubeDiff * 0.78, 0.72);
        result.diffuseIrradiance = shEnvironment + torchColor * 0.55;
        rawEnvSpecular = mix(rawEnvSpecular, cubeSpec * 0.95, mix(0.68, 0.42, isDay));
    } else {
        result.diffuseIrradiance = shEnvironment + torchColor;
    }

    float studioHighlight1 = pow(max(0.0, dot(R_world, normalize(vec3(0.6, 0.8, 0.4)))), exp2(clamp(8.0 * (1.0 - roughness), 1.0, 10.0)));
    float studioHighlight2 = pow(max(0.0, dot(R_world, normalize(vec3(-0.7, 0.3, -0.6)))), exp2(clamp(6.0 * (1.0 - roughness), 1.0, 8.0)));
    vec3 studioLights = vec3(1.0, 0.96, 0.92) * (studioHighlight1 * 1.25) + vec3(0.75, 0.88, 1.0) * (studioHighlight2 * 0.65);

    float sunSpec = pow(max(0.0, dot(R_world, mainLightDir_world)), exp2(clamp(8.0 * (1.0 - roughness), 2.0, 10.0)));
    vec3 sunLightDisc = vec3(1.15, 1.10, 1.00) * (sunSpec * isDay * 1.25);

    result.specularRadiance = mix(rawEnvSpecular + studioLights + sunLightDisc, shEnvironment, roughness * roughness);
    return result;
}

struct ProceduralGeometryDetail {
    vec3 perturbedNormal;
    float cavityAO;
};

ProceduralGeometryDetail computeProceduralBevelAndAO(vec3 vNorm) {
    ProceduralGeometryDetail outGeo;
    vec3 dNdx = dFdx(vNorm);
    vec3 dNdy = dFdy(vNorm);
    float curvature = length(dNdx) + length(dNdy);

    float bevelWeight = smoothstep(0.02, 0.45, curvature);
    vec3 bevelOffset = clamp((dNdx + dNdy) * (bevelWeight * 0.45), vec3(-0.20), vec3(0.20));
    vec3 nCandidate = vNorm + bevelOffset;
    if (dot(nCandidate, vNorm) < 0.55 || dot(nCandidate, vec3(0.0, 0.0, 1.0)) < -0.10) {
        nCandidate = vNorm;
    }
    outGeo.perturbedNormal = (length(nCandidate) > 1.0e-4) ? normalize(nCandidate) : vNorm;
    outGeo.cavityAO = clamp(1.0 - smoothstep(0.30, 2.0, curvature) * 0.55, 0.45, 1.0);
    return outGeo;
}

vec3 shade(vec3 albedo, float metal, float rough, vec3 N, vec3 V, vec3 geomViewNormal) {
    ProceduralGeometryDetail geo = computeProceduralBevelAndAO(geomViewNormal);
    vec3 geomBevelDelta = (geo.perturbedNormal - geomViewNormal) * 0.35;
    vec3 n = normalize(N + geomBevelDelta);
    float NdV = clamp(dot(n, V), 0.02, 1.0);
    float effectiveAO = geo.cavityAO;

    float rgh = clamp(rough, 0.08, 1.0);
    float alpha = rgh * rgh;
    float alpha2 = max(alpha * alpha, 0.0035);

    vec3 dNdx = dFdx(n);
    vec3 dNdy = dFdy(n);
    float normVar = clamp(dot(dNdx, dNdx) + dot(dNdy, dNdy), 0.0, 1.0);
    float geomRough2 = min(3.5 * normVar, 0.45);
    float effAlpha2 = clamp(alpha2 + geomRough2, 0.012, 1.0);

    vec3 F0 = mix(vec3(0.04), albedo, metal);
    vec2 dfg = envBRDFApprox(rgh, NdV);
    vec3 energyComp = 1.0 + F0 * (1.0 / max(dfg.x + dfg.y, 0.05) - 1.0);

    float albedoLuma = dot(albedo, vec3(0.299, 0.587, 0.114));
    float darkDielectric = (1.0 - metal) * smoothstep(0.35, 0.78, rgh) * (1.0 - smoothstep(0.06, 0.22, albedoLuma));

    vec3 sunDir = normalize(Light0_Direction);
    vec3 wSun = vec3(0.60, 0.40, 0.65);
    if (length(Light0_Direction) < 0.1) {
        float cy = cos(-uYaw), sy = sin(-uYaw);
        vec3 yRot = vec3(wSun.x * cy + wSun.z * sy, wSun.y, -wSun.x * sy + wSun.z * cy);
        float cp = cos(-uPitch), sp = sin(-uPitch);
        sunDir = normalize(vec3(yRot.x, yRot.y * cp - yRot.z * sp, yRot.y * sp + yRot.z * cp));
    } else {
        wSun = viewToWorld(sunDir, uYaw, uPitch);
    }

    vec3 fillDir = length(Light1_Direction) > 0.1
        ? normalize(Light1_Direction)
        : normalize(vec3(-sunDir.x * 0.7, -sunDir.y * 0.3 + 0.45, -sunDir.z));

    DynamicIBL ibl = evaluateDynamicHDR_IBL(n, V, rgh, lightCoord, wSun, uYaw, uPitch);

    vec3 dynLightCol = mix(vec3(1.00, 0.98, 0.94), vec3(1.0, 0.80, 0.56), lightCoord.x * (1.0 - lightCoord.y * 0.5) * 0.65);
    float dynLuma = dot(dynLightCol, vec3(0.299, 0.587, 0.114));
    dynLightCol = mix(dynLightCol, vec3(dynLuma), darkDielectric * 0.65);
    float iblDiffLuma = dot(ibl.diffuseIrradiance, vec3(0.299, 0.587, 0.114));
    vec3 envDiffIrrad = mix(ibl.diffuseIrradiance, vec3(iblDiffLuma), darkDielectric * 0.65);

    float NdL = clamp(dot(n, sunDir), 0.0, 1.0);
    vec3 H = normalize(V + sunDir);
    float NdH = clamp(dot(n, H), 0.0, 1.0);
    float VdH = clamp(dot(V, H), 0.0, 1.0);

    float D = D_GGX(NdH, effAlpha2);
    float Vis = Vis_SmithJoint(NdV, NdL, effAlpha2);
    vec3 F = F_Schlick(VdH, F0);
    vec3 specMain = min((D * Vis) * F * PI * NdL * dynLightCol * energyComp, vec3(3.5));

    float NdFill = clamp(dot(n, fillDir), 0.0, 1.0);
    vec3 Hfill = normalize(V + fillDir);
    float NdHfill = clamp(dot(n, Hfill), 0.0, 1.0);
    float VdHfill = clamp(dot(V, Hfill), 0.0, 1.0);
    float D_fill = D_GGX(NdHfill, effAlpha2);
    float Vis_fill = Vis_SmithJoint(NdV, NdFill, effAlpha2);
    vec3 F_fill = F_Schlick(VdHfill, F0);
    vec3 specFill = (D_fill * Vis_fill) * F_fill * PI * NdFill * envDiffIrrad * 0.35 * energyComp;

    vec3 singleSpecTotal = specMain + specFill;
    vec3 specDirect = (singleSpecTotal / (vec3(1.0) + singleSpecTotal * 0.45)) * effectiveAO;

    vec3 kD = (vec3(1.0) - F) * (1.0 - metal) * mix(1.0, 0.45, darkDielectric);
    vec3 diffMain = kD * (albedo / PI) * NdL * dynLightCol * PI;
    vec3 diffFill = (vec3(1.0) - F_fill) * (1.0 - metal) * mix(1.0, 0.45, darkDielectric) * (albedo / PI) * NdFill * envDiffIrrad * PI * 0.40;

    vec3 localLights = evalPointLight(uLightPos0, uLightCol0, fPos, n, V, NdV, albedo, metal, effAlpha2, F0, energyComp, darkDielectric)
                     + evalPointLight(uLightPos1, uLightCol1, fPos, n, V, NdV, albedo, metal, effAlpha2, F0, energyComp, darkDielectric)
                     + evalPointLight(uLightPos2, uLightCol2, fPos, n, V, NdV, albedo, metal, effAlpha2, F0, energyComp, darkDielectric)
                     + evalPointLight(uLightPos3, uLightCol3, fPos, n, V, NdV, albedo, metal, effAlpha2, F0, energyComp, darkDielectric)
                     + evalPointLight(uLightPos4, uLightCol4, fPos, n, V, NdV, albedo, metal, effAlpha2, F0, energyComp, darkDielectric)
                     + evalPointLight(uLightPos5, uLightCol5, fPos, n, V, NdV, albedo, metal, effAlpha2, F0, energyComp, darkDielectric);

    vec3 diffAO = gtaoMultiBounce(effectiveAO, albedo);
    float specAO = computeSpecularAO_Lagarde(NdV, effectiveAO, rgh);
    vec3 F90 = mix(vec3(1.0 - rgh), albedo * 1.15, metal);
    vec3 F_env = F0 + (max(F90, F0) - F0) * pow(1.0 - NdV, 5.0);
    vec3 specIndirect = ibl.specularRadiance * F_env * energyComp * (1.0 - alpha * 0.30) * specAO;
    vec3 envDiff = albedo * (1.0 - metal) * mix(1.0, 0.45, darkDielectric) * envDiffIrrad * (vec3(1.0) - F_env) * diffAO;
    envDiff += albedo * (metal * 0.06 + 0.025) * (envDiffIrrad + 0.15 * (1.0 - darkDielectric * 0.85));

    float rim = pow(clamp(1.0 - NdV, 0.0, 1.0), 4.0);
    vec3 cerakoteSheen = dynLightCol * (rim * 0.08 * (1.0 - metal * 0.6) * (1.0 - rgh) * (1.0 - rgh));

    specDirect = clamp(specDirect, vec3(0.0), vec3(4.50));
    specIndirect = clamp(specIndirect, vec3(0.0), vec3(3.20));

    vec3 directLight = (diffMain + diffFill + cerakoteSheen) * diffAO + specDirect + localLights * effectiveAO;
    vec3 indirectLight = envDiff + specIndirect;
    return directLight + indirectLight;
}

vec3 evalCustomFlowGlow() {
    if (uHasFlow < 0.5) {
        return vec3(0.0);
    }
    vec3 flowSample = texture(Sampler3, texCoord0, 0.25).rgb;
    float flowPeak = max(flowSample.r, max(flowSample.g, flowSample.b));
    float flowMask = smoothstep(0.10, 0.28, flowPeak);
    if (flowMask <= 0.001) {
        return vec3(0.0);
    }
    vec3 flowColLin = pow(max(flowSample, vec3(0.0)), vec3(2.2));
    float phase = fract(uTime * 0.45 + localPos.z * 0.55);
    float pulseCore = exp(-pow((phase - 0.50) / 0.11, 2.0));
    float pulseTrail = exp(-pow((phase - 0.38) / 0.20, 2.0)) * 0.35;
    float energy = 0.22 + pulseCore * 2.10 + pulseTrail * 0.75;
    return flowColLin * (flowMask * energy);
}

void main() {
    vec4 rawGun = texture(Sampler0, texCoord0);
    if (rawGun.a < 0.1) {
        discard;
    }

    vec3 geomNormal = normalize(viewNormal);
    vec3 normal = geomNormal;
    vec3 viewDir = length(fPos) > 1.0e-4 ? normalize(-fPos) : vec3(0.0, 0.0, 1.0);

    float lum = dot(rawGun.rgb, vec3(0.299, 0.587, 0.114));
    float metal = smoothstep(0.18, 0.72, lum) * 0.45;
    float rough = mix(0.52, 0.28, metal);
    float nmlAo = 1.0;

    if (uUseNormal > 0.5) {
        vec4 ns = texture(Sampler1, texCoord0, 1.0);
        if (dot(ns.rg, ns.rg) > 0.001) {
            vec2 duv1 = dFdx(texCoord0);
            vec2 duv2 = dFdy(texCoord0);
            vec3 dp1 = dFdx(fPos);
            vec3 dp2 = dFdy(fPos);
            float seamSafe = 1.0 - smoothstep(0.035, 0.085, max(length(duv1), length(duv2)));
            vec3 dp2perp = cross(dp2, normal);
            vec3 dp1perp = cross(normal, dp1);
            vec3 T = dp2perp * duv1.x + dp1perp * duv2.x;
            vec3 B = dp2perp * duv1.y + dp1perp * duv2.y;
            float maxLenSq = max(dot(T, T), dot(B, B));
            if (maxLenSq > 1.0e-10 && seamSafe > 0.01) {
                float invMax = inversesqrt(maxLenSq);
                mat3 TBN = mat3(T * invMax, B * invMax, normal);
                vec2 nxy = ns.rg * 2.0 - 1.0;
                float nz = sqrt(max(1.0 - dot(nxy, nxy), 0.0));
                vec3 perturbed = TBN * vec3(nxy * (0.30 * seamSafe), nz);
                if (dot(perturbed, perturbed) > 1.0e-5) {
                    normal = normalize(perturbed);
                }
            }
            nmlAo = mix(0.88, 1.0, smoothstep(0.35, 0.90, ns.b));
        }
    }

    if (uUseSpec > 0.5) {
        vec4 spc = texture(Sampler2, texCoord0, 1.60);
        float pRough = 1.0 - spc.r;
        rough = clamp(mix(pRough, pRough * pRough, 0.55), 0.28, 0.95);
        metal = smoothstep(0.45, 0.92, spc.g);
    }

    vec3 litColor = clamp(shade(rawGun.rgb * nmlAo, metal, rough, normal, viewDir, geomNormal), vec3(0.0), vec3(3.2));
    litColor += evalCustomFlowGlow();

    vec4 modCol = length(ColorModulator.rgb) > 0.001 ? ColorModulator : vec4(1.0);
    vec3 outColor = agxFilmic(litColor * modCol.rgb);

    fragColor = vec4(outColor, modCol.a);
}
