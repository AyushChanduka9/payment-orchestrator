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
}
