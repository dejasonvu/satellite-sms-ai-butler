plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    application
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    testImplementation(kotlin("test-junit"))
}

application {
    mainClass.set("pcs.sms.ExperimentKt")
}

tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}

// Record live model decisions through tools/model_proxy.py into a replay file (SPEC §3).
tasks.register<JavaExec>("recordReplay") {
    group = "application"
    description = "Record model decisions for a scenario: --args='SCENARIO.json OUTPUT_REPLAY.json [PROXY_URL] [PACE_MS]'"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("pcs.sms.ModelProxyKt")
    workingDir = rootProject.projectDir
}
