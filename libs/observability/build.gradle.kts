plugins { `java-test-fixtures` }

dependencies {
    api(platform(rootProject.libs.spring.boot.bom))
    api("org.springframework.boot:spring-boot-starter-actuator")
    api("io.micrometer:micrometer-registry-prometheus")
    // Only the API: the Java agent supplies the implementation. Without the agent it does nothing.
    implementation("io.opentelemetry:opentelemetry-api")
    testFixturesApi(platform(rootProject.libs.spring.boot.bom))
    testFixturesApi("io.opentelemetry:opentelemetry-api")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}
