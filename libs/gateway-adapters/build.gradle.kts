dependencies {
    api(project(":libs:core"))
    implementation(platform(rootProject.libs.spring.boot.bom))
    implementation("org.springframework:spring-web")
    implementation("com.fasterxml.jackson.core:jackson-databind")

    testImplementation(rootProject.libs.wiremock)
    testImplementation("org.testcontainers:junit-jupiter")
}

// The contract tests run the adapter against the REAL simulator, built from simulator/Dockerfile.
val buildSimulatorImage by tasks.registering(Exec::class) {
    description = "Builds the simulator image used by the contract tests."
    workingDir = rootProject.projectDir
    commandLine("docker", "build", "-q", "-t", "payorch-simulator:test", "-f", "simulator/Dockerfile", ".")
}
tasks.named("integrationTest") { dependsOn(buildSimulatorImage) }
