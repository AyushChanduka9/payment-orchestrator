dependencies {
    api(project(":libs:core"))
    implementation(platform(rootProject.libs.spring.boot.bom))
    api(platform(rootProject.libs.aws.bom))
    api("org.springframework.data:spring-data-redis")
    api("software.amazon.awssdk:sqs") {
        // The JDK's own HTTP client is enough for one queue. And Apache's must stay out: Spring picks
        // it up on sight, and it repeats requests by itself after a 503 (D-067).
        exclude("software.amazon.awssdk", "netty-nio-client")
        exclude("software.amazon.awssdk", "apache-client")
        exclude("software.amazon.awssdk", "apache5-client")
    }
    api("software.amazon.awssdk:url-connection-client")
    implementation("com.fasterxml.jackson.core:jackson-databind")

    testImplementation("org.testcontainers:testcontainers")
    testRuntimeOnly("io.lettuce:lettuce-core")
}

// Only integration tests here: both implementations are tested against real servers.
tasks.named<Test>("test") { failOnNoDiscoveredTests = false }
