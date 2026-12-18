plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

group = "com.poolminnows"
version = "0.1.0"

repositories {
    mavenCentral()
}

dependencies {
    implementation(libs.rating.engine)

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.auth)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.server.sse) // live updates
    implementation(libs.ktor.serialization.json)
    implementation(libs.coroutines.core)

    implementation(libs.hikari)
    implementation(libs.flyway.core)
    implementation(libs.flyway.postgresql)
    implementation(libs.postgresql)
    implementation(libs.logback)
    implementation(libs.bouncycastle) // Argon2id password hashing

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.content.negotiation)
    testImplementation(libs.embedded.postgres)
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass = "com.poolminnows.api.ApplicationKt"
}

tasks.test {
    useJUnitPlatform()
}

// API + embedded Postgres, for local development with no database setup.
tasks.register<JavaExec>("runDev") {
    group = "application"
    description = "Runs the API with dev auth against a throwaway embedded Postgres."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "com.poolminnows.api.DevServerKt"
}
