plugins {
    id("org.springframework.boot")
}

dependencies {
    implementation(platform(rootProject.libs.spring.boot.bom))
    implementation(project(":libs:core"))
    implementation(project(":libs:engine"))
    implementation(project(":libs:queue"))
    implementation(project(":libs:observability"))

    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation(testFixtures(project(":libs:engine")))
    testImplementation(rootProject.libs.jqwik) // property-based tests (listed in the spec's stack)
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation("org.testcontainers:postgresql")
    // Flyway only runs inside tests here; in Docker a separate one-shot container migrates (see DECISIONS.md).
    testImplementation("org.flywaydb:flyway-core")
    testImplementation("org.flywaydb:flyway-database-postgresql")
}

// Fixed name so the Dockerfile does not have to guess the version suffix.
tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    archiveFileName.set("app.jar")
}

// Each random history talks to a real database, so far fewer than jqwik's default 1000 tries.
tasks.named<Test>("integrationTest") {
    systemProperty("jqwik.tries.default", findProperty("propertyTries") ?: "100")
}
