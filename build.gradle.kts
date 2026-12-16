plugins {
    java
    id("net.neoforged.moddev") version "2.0.149"
}

group = "org.unitego"
version = "1.0.0"
java.toolchain.languageVersion = JavaLanguageVersion.of(25)

repositories {
    mavenCentral()
    exclusiveContent {
        forRepository { maven { url = uri("https://maven.firstdark.dev/snapshots") } }
        filter {
            includeGroup("com.lowdragmc.photon")
            includeGroup("com.lowdragmc.ldlib2")
            includeGroup("com.lowdragmc.kilagraph")
        }
    }
}

neoForge {
    version = "26.1.2.130"
    runs {
        create("client") {
            client()
            gameDirectory.set(layout.projectDirectory.dir("run/client"))
        }
    }
    mods {
        register("photon_mcp") { sourceSet(sourceSets.main.get()) }
    }
}

dependencies {
    implementation("com.lowdragmc.ldlib2:ldlib2-neoforge-26.1:26.1.2.49")
    implementation("com.lowdragmc.kilagraph:kilagraph-neoforge-26.1:26.1.0.18")
    implementation("com.lowdragmc.photon:photon-neoforge-26.1:26.1.2.12") { isTransitive = false }
}

tasks.withType<JavaCompile>().configureEach { options.encoding = "UTF-8" }
tasks.jar { from("LICENSE-MIT", "LICENSE-APACHE", "LICENSE-CC0") }

val npm = if (System.getProperty("os.name").startsWith("Windows")) listOf("cmd", "/d", "/c", "npm") else listOf("npm")
val bridge = layout.projectDirectory.dir("bridge")
val installBridge = tasks.register<Exec>("installBridge") {
    workingDir(bridge)
    commandLine(npm + listOf("ci", "--ignore-scripts", "--no-audit", "--no-fund"))
    inputs.files(bridge.file("package.json"), bridge.file("package-lock.json"))
    outputs.dir(bridge.dir("node_modules"))
}

tasks.register<Exec>("checkBridge") {
    dependsOn(installBridge)
    workingDir(bridge)
    commandLine(npm + listOf("run", "lint"))
}

val buildBridge = tasks.register<Exec>("buildBridge") {
    dependsOn(installBridge)
    workingDir(bridge)
    commandLine(npm + listOf("run", "build"))
    inputs.dir(bridge.dir("src"))
    inputs.dir(bridge.dir("scripts"))
    inputs.files(bridge.file("tsup.config.ts"), bridge.file("tsconfig.json"), bridge.file("package-lock.json"))
    outputs.dirs(bridge.dir("dist"), bridge.dir("consumer-bridge/scripts"))
}

tasks.register<Exec>("probeBridge") {
    dependsOn(buildBridge)
    workingDir(bridge)
    commandLine(npm + listOf("run", "check:tools"))
}

tasks.register<Sync>("packageConsumerBridge") {
    dependsOn(buildBridge)
    from(bridge.dir("dist")) { include("*.js"); into("dist") }
    from(bridge.dir("consumer-bridge/scripts")) { into("scripts") }
    from(bridge.file("package.json"))
    from("LICENSE-MIT", "LICENSE-APACHE", "LICENSE-CC0")
    into(layout.buildDirectory.dir("consumer-bridge"))
}
