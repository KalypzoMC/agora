import com.vanniktech.maven.publish.MavenPublishBaseExtension

plugins {
    alias(libs.plugins.maven.publish) apply false
}

allprojects {
    group = "de.kalypzo"
    // version: gradle.properties; CI release overrides it with -Pversion=<tag without "v">
    repositories {
        mavenCentral()
    }
}

// Maven Central for every module with the publish plugin: -SNAPSHOT versions go to the Central snapshot
// repository, others are released automatically. Each module adds its pom description.
subprojects {
    plugins.withId("com.vanniktech.maven.publish") {
        extensions.configure<MavenPublishBaseExtension> {
            publishToMavenCentral(automaticRelease = true)
            // Signing needs signingInMemoryKey (~/.gradle/gradle.properties or ORG_GRADLE_PROJECT_* in CI);
            // without it publishToMavenLocal still works, unsigned.
            if (providers.gradleProperty("signingInMemoryKey").orNull?.isNotBlank() == true) {
                signAllPublications()
            }
            pom {
                name = project.name
                inceptionYear = "2026"
                url = "https://github.com/KalypzoMC/agora"
                licenses {
                    license {
                        name = "MIT License"
                        url = "https://opensource.org/licenses/MIT"
                        distribution = "repo"
                    }
                }
                developers {
                    developer {
                        id = "kalypzo"
                        name = "Kalypzo"
                        url = "https://github.com/KalypzoMC"
                    }
                }
                scm {
                    url = "https://github.com/KalypzoMC/agora"
                    connection = "scm:git:https://github.com/KalypzoMC/agora.git"
                    developerConnection = "scm:git:ssh://git@github.com/KalypzoMC/agora.git"
                }
            }
        }
    }
}
