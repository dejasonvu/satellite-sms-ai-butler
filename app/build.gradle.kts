plugins {
    id("com.android.application")
    kotlin("android")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
}

android {
    namespace = "pcs.sms.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "pcs.sms.app"
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = "1.1"
    }

    flavorDimensions += "device"
    productFlavors {
        create("gateway") {
            dimension = "device"
            applicationIdSuffix = ".gateway"
            buildConfigField("boolean", "IS_GATEWAY", "true")
            resValue("string", "app_name", "SMS 管家")
        }
        create("client") {
            dimension = "device"
            applicationIdSuffix = ".client"
            buildConfigField("boolean", "IS_GATEWAY", "false")
            resValue("string", "app_name", "SMS 受限端")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets["main"].assets.srcDir(rootProject.file("fixtures"))
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

dependencies {
    implementation(project(":core"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
}
