
plugins {
    java
    id("org.springframework.boot") version "3.4.1"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "de.vnm"
version = "0.0.1"
description = "Read-through cache for SpaceTraders waypoint and shipyard data"

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

springBoot {
    mainClass.set("de.vnm.navigation.NavigationServiceApplication")
}

repositories {
    mavenCentral()
}

// Spring Boot 3.4 manages Testcontainers 1.20, which speaks a Docker API version that current engines (CI) refuse.
extra["testcontainers.version"] = "1.21.4"

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    // The plain driver, no Spring Data: the address is an SRV host, not a connection string (MongoSettings).
    implementation("org.mongodb:mongodb-driver-sync")
    // Only the one-off copy of the old store reads SQLite (meta#576); removed with it (meta#577).
    implementation("org.xerial:sqlite-jdbc:3.47.1.0")
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:2.7.0")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers")
}

tasks.withType<Test> {
    useJUnitPlatform()
}

// openapi.json is written by a tagged test class (OpenApiSpecWriter), never by the suite.
tasks.test {
    useJUnitPlatform {
        excludeTags("openapi")
    }
}

// Regenerates openapi.json in the repository root from the whole application context,
// through MockMvc, with a store address nothing answers on and the stub auth-service on a loopback
// port: no container, no external network. CI runs it and fails on any diff, so commit the result with the change behind it.
tasks.register<Test>("openapi") {
    description = "Regenerates openapi.json from the application context."
    group = "documentation"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("openapi")
    }
    systemProperty("openapi.output", layout.projectDirectory.file("openapi.json").asFile.absolutePath)
    // Always runs: the file is the product, and a hand-edited or deleted one must be rewritten.
    outputs.upToDateWhen { false }
}

// Only the executable jar is ever deployed; leaving the plain library jar enabled means
// build/libs holds two jars, and the Dockerfile's `COPY build/libs/*.jar app.jar` breaks
// the moment anything runs `build` instead of `bootJar`.
tasks.named<Jar>("jar") {
    enabled = false
}
