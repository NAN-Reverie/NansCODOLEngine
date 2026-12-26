package com.example.taczmeshloader.config;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;

/**
 * TML のクライアント設定（config/taczmeshloader-client.properties）。
 *
 * <p>Forge 1.20.1 版は Forge の設定機能（toml）を使うが、このプラットフォームでは
 * 追加の前提 MOD を増やさないよう、シンプルな properties 形式のファイルを自前で読む。
 * ゲームを起動したままファイルを書き換えて保存すると、1 秒以内に自動で読み直す。</p>
 */
public final class TmlClientConfig {

    /** Accelerated Rendering（AR）使用時のメッシュの描き方 */
    public enum ArMode {
        /** メッシュの形を AR に保存して描く（最も軽い） */
        MESH,
        /** メッシュ銃では AR を止める（以前の方式） */
        OFF
    }

    private static final Logger LOGGER = LogManager.getLogger("NCE");
    private static final Path FILE = Paths.get("config", "nan_codol_engine-client.properties");

    // ---- 標準値（Forge 1.20.1 版と同じ。シェーダー使用時も AR で描き、メッシュの影は描かない） ----
    private static volatile ArMode arMode = ArMode.MESH;
    private static volatile ArMode arModeWithShaders = ArMode.MESH;
    private static volatile boolean arForScopes = false;
    private static volatile boolean renderMeshShadows = false;
    private static volatile boolean debugStats = false;
    private static volatile boolean nceLightEnabled = true;
    private static volatile boolean nceLightNormal = true;
    private static volatile boolean nceLightSpec = true;
    private static volatile boolean nceLightFlow = true;
    private static volatile boolean nceLightCube = true;

    private static long lastCheck = 0L;
    private static long lastModified = Long.MIN_VALUE;

    private static ArMode lastLogged = null;
    private static Boolean lastShader = null;

    private TmlClientConfig() {}

    /** 1 秒に 1 回だけ、ファイルが変わっていたら読み直す（描画スレッドから呼ばれる） */
    private static void refresh() {
        long now = System.currentTimeMillis();
        if (now - lastCheck < 1000L) return;
        lastCheck = now;
        try {
            if (!Files.exists(FILE)) {
                writeDefaults();
            }
            long modified = Files.getLastModifiedTime(FILE).toMillis();
            if (modified == lastModified) return;
            lastModified = modified;

            Properties p = new Properties();
            try (Reader r = Files.newBufferedReader(FILE, StandardCharsets.UTF_8)) {
                p.load(r);
            }
            arMode = parseMode(p.getProperty("arMode"), ArMode.MESH);
            arModeWithShaders = parseMode(p.getProperty("arModeWithShaders"), ArMode.MESH);
            arForScopes = parseBool(p.getProperty("arForScopes"), false);
            renderMeshShadows = parseBool(p.getProperty("renderMeshShadows"), false);
            debugStats = parseBool(p.getProperty("debugStats"), false);
            nceLightEnabled = parseBool(p.getProperty("nceLightEnabled"), true);
            nceLightNormal = parseBool(p.getProperty("nceLightNormal"), true);
            nceLightSpec = parseBool(p.getProperty("nceLightSpec"), true);
            nceLightFlow = parseBool(p.getProperty("nceLightFlow"), true);
            nceLightCube = parseBool(p.getProperty("nceLightCube"), true);
            LOGGER.info("[NCE] Config loaded: arMode={} arModeWithShaders={} arForScopes={} renderMeshShadows={} debugStats={} nceLight={} (n={} s={} f={} cube={})",
                    arMode, arModeWithShaders, arForScopes, renderMeshShadows, debugStats,
                    nceLightEnabled, nceLightNormal, nceLightSpec, nceLightFlow, nceLightCube);
        } catch (Throwable t) {
            LOGGER.warn("[NCE] Failed to read {}: {}", FILE, t.toString());
        }
    }

    private static void writeDefaults() throws Exception {
        Files.createDirectories(FILE.getParent());
        String text = String.join("\n",
                "# [NCE] Nan's CODOL Engine client settings. Changes are applied while the game is running.",
                "#",
                "# How mesh guns are drawn when Accelerated Rendering is installed (no shader pack).",
                "# MESH = cache the mesh in AR (fastest), OFF = do not use AR for mesh guns (old behavior).",
                "arMode=MESH",
                "# Same as arMode, but used while a shader pack is active.",
                "# MESH is safe as long as renderMeshShadows is false (mesh shadows can draw broken black spikes).",
                "arModeWithShaders=MESH",
                "# Also use AR for scopes and sights in first person (false = old stencil path; the gun itself still uses AR).",
                "arForScopes=false",
                "# Whether mesh parts cast shadows while a shader pack is active.",
                "renderMeshShadows=false",
                "# Write rendering statistics of mesh guns to latest.log every 5 seconds.",
                "debugStats=false",
                "# Built-in slim NAN PBR lighting engine for mesh guns (auto-disabled when Iris/Oculus shader pack is active).",
                "nceLightEnabled=true",
                "nceLightNormal=true",
                "nceLightSpec=true",
                "nceLightFlow=true",
                "nceLightCube=true",
                "");
        try (Writer w = Files.newBufferedWriter(FILE, StandardCharsets.UTF_8)) {
            w.write(text);
        }
    }

    private static ArMode parseMode(String v, ArMode def) {
        if (v == null) return def;
        try {
            return ArMode.valueOf(v.trim().replace("\"", "").toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return def;
        }
    }

    private static boolean parseBool(String v, boolean def) {
        if (v == null) return def;
        String s = v.trim().replace("\"", "").toLowerCase(java.util.Locale.ROOT);
        if (s.equals("true")) return true;
        if (s.equals("false")) return false;
        return def;
    }

    /** シェーダーの影の描画中で、かつメッシュの影を描かない設定なら true */
    public static boolean skipMeshInThisShadowPass() {
        refresh();
        if (renderMeshShadows) return false;
        return com.example.taczmeshloader.render.RenderStats.pass() == 1;
    }

    /** 一人称のスコープ・サイトも AR で描くか */
    public static boolean arForScopes() {
        refresh();
        return arForScopes;
    }

    /** 計測ログを出すか */
    public static boolean debugStats() {
        refresh();
        return debugStats;
    }

    public static boolean isNceLightEnabled() {
        refresh();
        return nceLightEnabled;
    }

    public static void setNceLightEnabled(boolean enabled) {
        nceLightEnabled = enabled;
    }

    public static boolean isNceLightNormalEnabled() {
        refresh();
        return nceLightNormal;
    }

    public static void setNceLightNormalEnabled(boolean enabled) {
        nceLightNormal = enabled;
    }

    public static boolean isNceLightSpecEnabled() {
        refresh();
        return nceLightSpec;
    }

    public static void setNceLightSpecEnabled(boolean enabled) {
        nceLightSpec = enabled;
    }

    public static boolean isNceLightFlowEnabled() {
        refresh();
        return nceLightFlow;
    }

    public static void setNceLightFlowEnabled(boolean enabled) {
        nceLightFlow = enabled;
    }

    public static boolean isNceLightCubeEnabled() {
        refresh();
        return nceLightCube;
    }

    public static void setNceLightCubeEnabled(boolean enabled) {
        nceLightCube = enabled;
    }

    public static String formatNceLightStatus() {
        return "§eNCE光照=" + (nceLightEnabled ? "§a开" : "§c关")
                + " §7| " + (nceLightNormal ? "§a法线=开" : "§c法线=关")
                + " §7| " + (nceLightSpec ? "§a高光图=开" : "§c高光图=关")
                + " §7| " + (nceLightFlow ? "§a流光=开" : "§c流光=关")
                + " §7| " + (nceLightCube ? "§a六向环境光=开" : "§c六向环境光=关");
    }

    /** 今の状況（シェーダーの有無）に応じた AR の描き方 */
    public static ArMode currentArMode() {
        refresh();
        boolean shader;
        try {
            shader = com.tacz.guns.compat.iris.IrisCompat.isUsingRenderPack();
        } catch (Throwable t) {
            shader = false;
        }
        ArMode mode = shader ? arModeWithShaders : arMode;
        if (mode != lastLogged || lastShader == null || lastShader != shader) {
            lastLogged = mode;
            lastShader = shader;
            LOGGER.info("[NCE] AR mode = {} (shader pack active = {})", mode, shader);
        }
        return mode;
    }
}
