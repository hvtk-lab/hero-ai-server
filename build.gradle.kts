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

kotlin {
    jvmToolchain(21)
}

application {
    mainClass.set("io.github.hvtklab.heroai.server.HeroAiApplicationKt")
    applicationDefaultJvmArgs = listOf("-Xmx128m")
}

dependencies {
    implementation(libs.bundles.contract)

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

// Release builds supply the Windows image created by jlink.
providers.gradleProperty("windowsRuntime").orNull?.let { image ->
    tasks.distZip {
        from(image) { into("${project.name}-$version/runtime") }
    }
    tasks.startScripts {
        doLast {
            val script = windowsScript.readText()
            windowsScript.writeText("@setlocal\r\n@set \"JAVA_HOME=%~dp0..\\runtime\"\r\n" + script)
        }
    }
}
