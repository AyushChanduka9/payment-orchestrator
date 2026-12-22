plugins { `java-test-fixtures` }

// The payment engine's persistence and flow, shared by the API (request path) and the worker
// (resolver, sweeper, reversals): both must change payment state through the SAME code.
dependencies {
    api(project(":libs:core"))
    api(project(":libs:routing"))
    api(project(":libs:gateway-adapters"))
    api(project(":libs:observability"))
    implementation(platform(rootProject.libs.spring.boot.bom))
    api("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("com.fasterxml.jackson.core:jackson-databind")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
}

// Shared test support (scripted gateways, a migrated Postgres) for the API and the worker.
dependencies {
    testFixturesApi(project(":libs:core"))
    testFixturesApi(project(":libs:gateway-adapters"))
    testFixturesApi(testFixtures(project(":libs:observability")))
    testFixturesApi(platform(rootProject.libs.spring.boot.bom))
    testFixturesApi("org.springframework.boot:spring-boot-starter-jdbc")
    testFixturesApi("org.testcontainers:postgresql")
    testFixturesApi("org.flywaydb:flyway-core")
    testFixturesApi("org.flywaydb:flyway-database-postgresql")
    testFixturesRuntimeOnly("org.postgresql:postgresql")
}
