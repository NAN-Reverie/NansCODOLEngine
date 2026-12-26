plugins {
    id("net.neoforged.moddev") version "2.0.+"
}

val modId = "nan_codol_engine"
group = "com.example"
version = "1.0.5"

base {
    archivesName.set("nan_codol_engine-neoforge-1.21.1")
}

neoForge {
    version = "21.1.233"   // update as needed

    parchment {
        mappingsVersion = "2024.11.17"
        minecraftVersion = "1.21.1"
    }

    mods {
        create(modId) {
            sourceSet(sourceSets["main"])
        }
    }

    runs {
        create("client") {
            client()
        }
    }
}

repositories {
    mavenLocal()
    mavenCentral()
    maven("https://jitpack.io") {
        content {
            includeGroup("com.github.rtyley")
            includeGroup("com.github.FiguraMC.luaj")
            // TacZ 1.2.0 (official NeoForge build): SimpleBedrockModel source
            includeGroup("com.github.mcmodderanchor")
        }
    }
    maven("https://maven.shedaniel.me")
    maven("https://maven.kosmx.dev")
    maven("https://maven.blamejared.com")
    maven {
        url = uri("https://maven.architectury.dev")
        content {
            includeGroup("dev.architectury")
        }
    }
    maven {
        url = uri("https://maven.latvian.dev/releases")
        content {
            includeGroup("dev.latvian.mods")
            includeGroup("dev.latvian.apps")
        }
    }
    exclusiveContent {
        forRepository {
            maven {
                name = "Modrinth"
                url = uri("https://api.modrinth.com/maven")
            }
        }
        filter {
            includeGroup("maven.modrinth")
        }
    }
    exclusiveContent {
        forRepository {
            maven {
                name = "CurseForge"
                url = uri("https://cursemaven.com")
            }
        }
        filter {
            includeGroup("curse.maven")
        }
    }
    flatDir {
        dir("libs")
    }
}

dependencies {
    // TacZ 1.2.0 (official NeoForge build) from CurseForge (9454361 = tacz-neoforge-1.21.1-1.2.0.jar)
    implementation("curse.maven:timeless-and-classics-zero-1028108:9454361")
    // SimpleBedrockModel used internally by TacZ 1.2.0
    implementation("com.github.mcmodderanchor:simplebedrockmodel:2.6.2-neoforge-mc1.21.1")

    implementation("curse.maven:accelerated-rendering-1314021:8448200")

    implementation("curse.maven:lr-tactical-1-21-1-1432620:8745260")

}

