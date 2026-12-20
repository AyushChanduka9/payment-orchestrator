plugins {
    alias(libs.plugins.spring.boot) apply false
    alias(libs.plugins.spotless)
}

// Settings shared by every Java module. Per-module build files only add what is specific to them.
// Only leaf modules: ":libs" and ":services" are just folders.
configure(subprojects.filter { it.childProjects.isEmpty() }) {
    apply(plugin = "java-library")
    apply(plugin = "com.diffplug.spotless")

    group = "dev.payorch"
    version = "0.1.0-SNAPSHOT"

    repositories { mavenCentral() }

    extensions.configure<JavaPluginExtension> {
        toolchain { languageVersion.set(JavaLanguageVersion.of(21)) }
    }

    extensions.configure<com.diffplug.gradle.spotless.SpotlessExtension> {
        java {
            googleJavaFormat(rootProject.libs.versions.google.java.format.get())
            target("src/**/*.java")
        }
    }

    dependencies {
        "testImplementation"(platform(rootProject.libs.junit.bom))
        "testImplementation"(rootProject.libs.junit.jupiter)
        "testImplementation"(rootProject.libs.assertj)
        "testRuntimeOnly"(rootProject.libs.junit.platform.launcher)
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        testLogging { events("failed", "skipped") }
    }
    // Fast unit tests run on `test`; Testcontainers tests are named *IT and run on `integrationTest`.
    tasks.named<Test>("test") { exclude("**/*IT.class") }

    val integrationTest = tasks.register<Test>("integrationTest") {
        description = "Runs *IT tests (Testcontainers; needs Docker)."
        group = "verification"
        val testSources = project.the<SourceSetContainer>()["test"]
        testClassesDirs = testSources.output.classesDirs
        classpath = testSources.runtimeClasspath
        useJUnitPlatform()
        include("**/*IT.class")
        shouldRunAfter(tasks.named("test"))
    }
    tasks.named("check") { dependsOn(integrationTest) }
}
