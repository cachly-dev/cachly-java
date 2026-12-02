// cachly Java SDK – Gradle build (alternative to pom.xml)
// Use either `mvn package` or `./gradlew build` – both work.

plugins {
    `java-library`
    `maven-publish`
}

group = "dev.cachly"
version = "0.1.0-beta.1"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
    withJavadocJar()
    withSourcesJar()
}

repositories {
    mavenCentral()
}

dependencies {
    // Redis client
    api("redis.clients:jedis:5.1.0")

    // JSON serialization
    api("com.fasterxml.jackson.core:jackson-databind:2.17.0")

    // Test
    testImplementation(platform("org.junit:junit-bom:5.10.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.mockito:mockito-core:5.11.0")
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
    }
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            artifactId = "cachly-java"
            from(components["java"])
            pom {
                name.set("cachly-java")
                description.set("Community-maintained Java client for the cachly cache API. cachly is shared team memory for AI coding tools: https://cachly.dev")
                url.set("https://cachly.dev")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
                developers {
                    developer {
                        id.set("cachlydev")
                        name.set("cachly.dev")
                        email.set("hello@cachly.dev")
                    }
                }
                scm {
                    url.set("https://github.com/cachlydev/sdk-java")
                }
            }
        }
    }
}

