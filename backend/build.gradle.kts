@file:Suppress("PropertyName", "LocalVariableName")

val logback_version: String by project
val exposed_version: String by project
val hikaricp_version: String by project
val koin_version: String by project
val jline_version: String by project
val postgresql_version: String by project

plugins {
    kotlin("jvm") version "2.3.10"
    kotlin("plugin.serialization") version "2.3.10"
    id("io.ktor.plugin") version "3.4.0"
}

group = "dev.voirilyn.voirilean"
version = "0.1.0"

application {
    mainClass.set("dev.voirilyn.voirilean.VoirileanKt")
    val isDevelopment: Boolean = project.ext.has("development")
    applicationDefaultJvmArgs = listOf("-Dio.ktor.development=$isDevelopment")
}

repositories {
    mavenCentral()
    maven(url = "https://jitpack.io")
}

dependencies {
    // ktor server
    implementation(kotlin("reflect"))
    implementation("io.ktor:ktor-server-core")
    implementation("io.ktor:ktor-server-core-jvm")
    implementation("io.ktor:ktor-server-netty-jvm")
    implementation("io.ktor:ktor-server-auth-jvm")
    implementation("io.ktor:ktor-server-auth-jwt-jvm")
    implementation("io.ktor:ktor-server-content-negotiation")
    implementation("io.ktor:ktor-server-status-pages")
    implementation("io.ktor:ktor-server-cors-jvm")
    implementation("io.ktor:ktor-server-rate-limit-jvm")
    implementation("io.ktor:ktor-server-websockets")
    implementation("io.ktor:ktor-server-auto-head-response-jvm")
    implementation("io.ktor:ktor-server-call-logging-jvm")
    implementation("io.ktor:ktor-server-sse")
    implementation("io.ktor:ktor-server-compression-jvm")

    // ktor client
    implementation("io.ktor:ktor-client-core-jvm")
    implementation("io.ktor:ktor-client-cio")
    implementation("io.ktor:ktor-client-content-negotiation")
    implementation("io.ktor:ktor-client-websockets")

    // ktor common & serialization
    implementation("io.ktor:ktor-serialization-kotlinx-json-jvm")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")

    // utils
    implementation("ch.qos.logback:logback-classic:$logback_version")
    implementation("com.charleskorn.kaml:kaml:0.80.0")
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.fusesource.jansi:jansi:2.4.1")
    implementation("org.jline:jline:$jline_version")
    implementation("at.favre.lib:bcrypt:0.10.2")

    // postgresql & exposed
    implementation("org.postgresql:postgresql:$postgresql_version")
    implementation("org.jetbrains.exposed:exposed-core:$exposed_version")
    implementation("org.jetbrains.exposed:exposed-dao:$exposed_version")
    implementation("org.jetbrains.exposed:exposed-jdbc:$exposed_version")
    implementation("org.jetbrains.exposed:exposed-json:$exposed_version")
    implementation("org.jetbrains.exposed:exposed-kotlin-datetime:$exposed_version")
    implementation("com.zaxxer:HikariCP:$hikaricp_version")

    // koin
    implementation(platform("io.insert-koin:koin-bom:$koin_version"))
    implementation("io.insert-koin:koin-core")
    implementation("io.insert-koin:koin-ktor")
    implementation("io.insert-koin:koin-logger-slf4j")

    implementation("me.nullaqua:BluestarAPI-kotlin:4.3.7")
    implementation("me.nullaqua:BluestarAPI-kotlin-reflect:4.3.7")

    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host")
}

kotlin {
    jvmToolchain(17)
}

ktor {
    fatJar {
        allowZip64 = true
        archiveFileName = "voirilean.jar"
    }
}

val unitChecks by sourceSets.creating {
    kotlin.srcDir(rootProject.file("../test/scripts"))
    kotlin.include("UnitChecks.kt")
    compileClasspath += sourceSets.main.get().output + configurations.runtimeClasspath.get()
    runtimeClasspath += output + compileClasspath
}

val compileUnitChecksKotlinTask = tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileUnitChecksKotlin") {
    destinationDirectory.set(rootProject.file("../test/build/unit-checks/classes"))
}

tasks.named<ProcessResources>("processUnitChecksResources") {
    destinationDir = rootProject.file("../test/build/unit-checks/resources")
}

tasks.register<JavaExec>("unitChecks") {
    group = "verification"
    description = "Runs standalone Kotlin unit checks from test/scripts/UnitChecks.kt"
    dependsOn(compileUnitChecksKotlinTask, "shadowJar")
    workingDir = rootProject.projectDir.parentFile
    classpath = files(
        compileUnitChecksKotlinTask.flatMap { it.destinationDirectory },
        sourceSets.main.get().output,
        configurations.runtimeClasspath.get(),
    )
    mainClass.set("UnitChecksKt")
}
