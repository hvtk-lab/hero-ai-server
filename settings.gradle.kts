pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}

val usePublishedContract = providers.gradleProperty("usePublishedContract").orNull == "true"

dependencyResolutionManagement {
    repositories {
        if (usePublishedContract) {
            exclusiveContent {
                forRepository {
                    maven {
                        url = uri("https://maven.pkg.github.com/hvtk-lab/hero-ai-contract")
                        credentials {
                            username = providers.environmentVariable("GITHUB_ACTOR").orNull
                            password = providers.environmentVariable("GITHUB_TOKEN").orNull
                        }
                    }
                }
                filter { includeGroup("io.github.hvtklab.heroai") }
            }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "hero-ai-server"

if (!usePublishedContract) {
    includeBuild("../hero-ai-contract")
}
