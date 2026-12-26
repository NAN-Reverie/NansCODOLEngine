# [NCE] Nan's CODOL Engine

- **Mod ID**: `nan_codol_engine`
- **Version**: `1.0.5`
- **Target**: Minecraft `1.21.1` / NeoForge `21.1.x` / TaCZ `1.2.0+`
- **License**: `GPL-3.0-only` (see [LICENSE](LICENSE))

## Attribution (GPL-3.0)

**[NCE] Nan's CODOL Engine** is a modified fork of **TacZ Mesh Loader** by **VellEagle**:
- Upstream GitHub: https://github.com/VellEagle/TacZMeshLoader
- Upstream CurseForge: https://www.curseforge.com/minecraft/mc-mods/tacz-mesh-loader
- Upstream License: GNU General Public License v3.0 (`GPL-3.0-only`)

This mod replaces `taczmeshloader` directly and declares it as `incompatible` in `META-INF/neoforge.mods.toml` to prevent duplicate loading. All third-party gunpacks are distributed separately — this repository contains engine source code and original GLSL shaders only.

Design concepts for weapon FX orchestration were informed by community projects including `TML-Fork` (by yuye, GPL-3.0).

## Engine Extensions over Upstream TML

- **Built-in Slim NAN PBR Lighting Engine** (`nce_nan_light`, `NceLightRenderType`, `NceSceneLightProbe`):
  - `#version 150` standalone PBR pipeline with GGX/SmithJoint/Schlick, Filament multi-scattering energy compensation, GTAO multi-bounce, Lagarde SpecAO, Cerakote grazing rim, and AgX Filmic highlight rolloff.
  - Up to 6 clustered nearby emissive block point lights, live sky/horizon/ground bounce probing, and **toggleable 6-direction Ambient Cube** (`uProbePosX..uProbeNegZ`) for indoor/cave adaptation.
  - Automatic companion map discovery (`_n.png`, `_s.png`, `_flow.png`) from resource packs and external `tacz/` folder/zip gunpacks with hardware trilinear mipmaps + 16x anisotropic filtering.
  - Runtime command: `/ncenginelight [status|on|off|normal on|off|spec on|off|flow on|off|cube on|off|reload]`.
  - Automatically yields when an Iris/Oculus shader pack is active or another mod replaces the cutout `RenderType`.
- **2-Segment Elbow-Jointed Arms** (`JointedArmRenderer`): per-gun opt-in upper-arm + forearm rendering driven by forward-kinematics animation exports.
- **Gunpack-Driven Holographic Kill Counter** (`KillCounterRenderer`): gun-body-bound projector lens, floating hologram counter, and gradient scanning laser beam. Loads `<ns>:textures/hud/<gun>_counter_*.png` or `<ns>:textures/hud/ammocounter*.png` directly from gunpacks, with a built-in procedural wireframe & 7-segment pixel fallback.
- **Soft-Additive Fresnel Shader** (`tml_soft_additive` / `MeshyRenderTypes.SOFT_ADDITIVE_TRANSPARENCY`): true `SRC_ALPHA, ONE` blending with grazing-angle Fresnel fade.
- **Procedural GLSL Tesla Arcs & Weapon FX Engine** (`tml_tesla_arc`, `TeslaArcRenderer`, `NceWeaponFxEngine`): textureless FBM electric plasma arcs, anchor registry (`TmlFxAnchorRegistry`), dynamic state API (`TmlDynamicState`), and optional soft reflection bridge to LumenFX.
- **TSO / 2D Scope & AR/LOD Compatibility**: stencil/PiP lens compatibility, per-gun Accelerated Rendering opt-out, and LOD model switching support.
- **Compatibility**: Internal package `com.example.taczmeshloader` is intentionally preserved for Mixin/reflection compatibility with external addon mods.

## Building

Requires Java 21 (e.g. Zulu 21):

```powershell
$env:JAVA_HOME = "C:\Program Files\Zulu\zulu-21"
.\gradlew.bat build
```

Output JAR: `build/libs/nan_codol_engine-neoforge-1.21.1-1.0.5.jar`.
