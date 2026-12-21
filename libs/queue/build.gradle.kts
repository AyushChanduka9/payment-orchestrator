dependencies {
    api(project(":libs:core"))
    implementation(platform(rootProject.libs.spring.boot.bom))
    implementation("org.springframework.data:spring-data-redis")
}
