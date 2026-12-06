pluginManagement {
    plugins {
        id("com.android.application") version "8.9.2"
        kotlin("android") version "2.1.21"
        kotlin("jvm") version "2.1.21"
        kotlin("plugin.compose") version "2.1.21"
        kotlin("plugin.serialization") version "2.1.21"
    }
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "PcsSmsButler"
include(":core")
if (!providers.gradleProperty("coreOnly").isPresent) {
    include(":app")
}
