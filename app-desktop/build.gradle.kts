import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
}

kotlin {
    jvmToolchain(libs.versions.jvm.target.get().toInt())
}

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation(libs.kotlinx.coroutines.swing)
    // Termius's local key lives in the system keychain, next to ours.
    implementation(libs.java.keyring)

    testImplementation(kotlin("test"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
}

// The release workflow passes the tag's version with -PappVersion; macOS refuses versions that start with 0.
val appVersion = providers.gradleProperty("appVersion").getOrElse("1.0.0")
require(Regex("[1-9][0-9]*\\.[0-9]+\\.[0-9]+").matches(appVersion)) { "appVersion must look like 1.2.3, got $appVersion" }

compose.desktop {
    application {
        mainClass = "dev.eltermino.desktop.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "El Termino"
            packageVersion = appVersion
            description = "Client SSH e SFTP"
            vendor = "Woosheet"
            // What suggestRuntimeModules finds, plus what is only loaded at run time:
            // the EC and EdDSA providers for keys and key exchange, and the extra charsets.
            modules(
                "java.instrument", "java.management", "java.rmi", "java.security.jgss", "java.sql",
                "jdk.security.auth", "jdk.unsupported", "jdk.crypto.ec", "jdk.charsets",
            )
            appResourcesRootDir.set(layout.buildDirectory.dir("app-resources"))
            macOS {
                bundleID = "dev.eltermino.desktop"
                iconFile.set(project.file("packaging/icon.icns"))
            }
            windows {
                iconFile.set(project.file("packaging/icon.ico"))
            }
            linux {
                // Debian package names take no spaces or capitals.
                packageName = "el-termino"
                iconFile.set(project.file("packaging/icon.png"))
            }
        }
    }
}

// Touch ID: the JVM can't reach LocalAuthentication, so a small program in the app asks for it.
val compileTouchId = tasks.register<Exec>("compileTouchId") {
    val source = file("native/touchid.swift")
    val output = layout.buildDirectory.file("app-resources/macos/touchid")
    val canCompile = System.getProperty("os.name").startsWith("Mac") && file("/usr/bin/swiftc").exists()
    onlyIf { canCompile }
    inputs.file(source)
    outputs.file(output)
    commandLine("sh", "-c", "mkdir -p \"\$(dirname \"\$1\")\" && /usr/bin/swiftc -O \"\$0\" -o \"\$1\"", source.path, output.get().asFile.path)
}
tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(compileTouchId) }

// The DMG to hand out: the app next to a link to Applications, built by packaging/make-dmg.sh.
tasks.register<Exec>("packageShareableDmg") {
    group = "compose desktop"
    description = "Builds a DMG with the app and a link to Applications, ready to drag in."
    dependsOn("createDistributable")
    val app = layout.buildDirectory.dir("compose/binaries/main/app/El Termino.app")
    val dmg = layout.buildDirectory.file("dmg/El Termino-$appVersion.dmg")
    val script = file("packaging/make-dmg.sh")
    val icon = file("packaging/icon.icns")
    inputs.dir(app)
    inputs.files(script, icon)
    outputs.file(dmg)
    commandLine("sh", script.path, app.get().asFile.path, icon.path, dmg.get().asFile.path)
}

// For trying the AI access from a build started with Gradle: the MCP bridge of this build as a
// script, to give Claude Code instead of the installed app's launcher (see README).
tasks.register("mcpBridgeScript") {
    group = "application"
    description = "Writes build/mcp/eltermino-mcp, which runs this build's MCP bridge."
    val classpath = sourceSets.main.get().runtimeClasspath
    val launcher = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(libs.versions.jvm.target.get().toInt())) }
    val script = layout.buildDirectory.file("mcp/eltermino-mcp")
    dependsOn(classpath)
    inputs.files(classpath)
    outputs.file(script)
    doLast {
        val file = script.get().asFile
        file.parentFile.mkdirs()
        val java = launcher.get().executablePath.asFile.absolutePath
        file.writeText("#!/bin/sh\nexec \"$java\" -cp \"${classpath.asPath}\" dev.eltermino.desktop.MainKt --mcp \"\$@\"\n")
        file.setExecutable(true)
    }
}
