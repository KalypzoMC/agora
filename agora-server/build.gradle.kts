plugins {
    `java-library`
    application
    alias(libs.plugins.maven.publish)
    alias(libs.plugins.jib)
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

application {
    mainClass = "de.kalypzo.agora.Main"
}

dependencies {
    api(project(":agora-proto"))
    implementation(libs.grpc.netty.shaded)
    implementation(libs.grpc.services)
    implementation(libs.grpc.inprocess)
    implementation(libs.protobuf.java.util)
    implementation(libs.hikaricp)
    implementation(libs.flyway.core)
    implementation(libs.flyway.database.postgresql)
    implementation(libs.postgresql)
    implementation(libs.slf4j.api)
    runtimeOnly(libs.logback.classic)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.assertj.core)
    testImplementation(platform(libs.testcontainers.bom))
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.awaitility)
    testImplementation(libs.logback.classic)
}

tasks.test {
    useJUnitPlatform()
}

// Also on Maven Central (besides the Docker image), so Pantheon's integration tests can start it in-process.
mavenPublishing {
    pom { description = "Agora gRPC server: player data, presence and messaging for Pantheon." }
}

// Local: jibDockerBuild -> agora:<version>. CI pushes to ghcr.io via -Djib.to.image/-Djib.to.tags.
jib {
    from { image = "eclipse-temurin:25-jre" }
    to { image = "agora:${project.version}" }
    container {
        mainClass = "de.kalypzo.agora.Main"
        ports = listOf("9090")
        creationTime = "USE_CURRENT_TIMESTAMP"
        jvmFlags = listOf("--enable-native-access=ALL-UNNAMED", "-XX:MaxRAMPercentage=75")
        // source links the ghcr.io package to the repository; title/description/version replace the base image's.
        labels = mapOf(
            "org.opencontainers.image.source" to "https://github.com/KalypzoMC/agora",
            "org.opencontainers.image.title" to "agora",
            "org.opencontainers.image.description" to "Agora gRPC server: player data, presence and messaging for Pantheon.",
            "org.opencontainers.image.version" to project.version.toString(),
        )
    }
}
