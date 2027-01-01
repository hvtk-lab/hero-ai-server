plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    application
}

group = "io.github.hvtklab.heroai.server"
version = providers.gradleProperty("version").orNull
    ?.takeIf { it != "unspecified" }
    ?: "0.1.0-SNAPSHOT"

tasks.jar {
    manifest.attributes("Implementation-Version" to project.version.toString())
}

kotlin {
    jvmToolchain(21)
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

application {
    mainClass.set("io.github.hvtklab.heroai.server.HeroAiApplicationKt")
    applicationDefaultJvmArgs = listOf("-Xmx128m")
}

dependencies {
    implementation(libs.hero.ai.contract)

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    implementation(libs.room3.runtime)
    ksp(libs.room3.compiler)
    implementation(libs.sqlite.bundled)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.slf4j.simple)

    testImplementation(kotlin("test-junit5"))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
}

val generatedGenealogyIndexDir = layout.buildDirectory.dir("generated/resources/genealogy")
val generateGenealogyPackIndex by tasks.registering {
    val packDir = layout.projectDirectory.dir("src/main/resources/genealogy")
    val outDir = generatedGenealogyIndexDir
    inputs.dir(packDir)
    outputs.dir(outDir)
    doLast {
        val dir = packDir.asFile
        val names = dir.listFiles { file -> file.isFile && file.extension == "json" && file.name != "packs.json" }
            ?.map { it.name }
            ?.sorted()
            .orEmpty()
        val indexFile = outDir.get().asFile.resolve("genealogy/packs.json")
        indexFile.parentFile.mkdirs()
        indexFile.writeText(
            names.joinToString(separator = ",\n  ", prefix = "[\n  ", postfix = "\n]\n") { "\"$it\"" },
            Charsets.UTF_8,
        )
    }
}

sourceSets.named("main") {
    resources.srcDir(generateGenealogyPackIndex)
}

// Opt in only for the Windows distribution. Local builds use the developer JDK.
if (providers.gradleProperty("bundleWindowsRuntime").orNull == "true") {
    val runtimeDir = layout.buildDirectory.dir("windows-runtime")
    val jdk = providers.environmentVariable("JAVA_HOME").get()
    val createRuntime by tasks.registering(Exec::class) {
        val output = runtimeDir.get().asFile
        outputs.dir(output)
        inputs.file("$jdk/release")
        // jlink requires a non-existent output directory.
        doFirst { check(output.deleteRecursively()) }
        executable = "$jdk/bin/jlink.exe"
        args(
            "--add-modules", "java.sql,java.management,java.naming,java.instrument,jdk.unsupported,jdk.crypto.ec",
            "--strip-debug", "--no-header-files", "--no-man-pages",
            "--output", output.absolutePath
        )
    }
    tasks.distZip {
        from(createRuntime) { into("${project.name}-$version/runtime") }
    }
    tasks.startScripts {
        doLast {
            val script = windowsScript.readText()
            windowsScript.writeText("@setlocal\r\n@set \"JAVA_HOME=%~dp0..\\runtime\"\r\n" + script)
        }
    }
}
