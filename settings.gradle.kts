pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    // Lets Gradle download the Java 21 toolchain automatically when the machine has a different JDK.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "payment-orchestrator"

include(
    "libs:core",
    "libs:routing",
    "libs:gateway-adapters",
    "libs:queue",
    "libs:observability",
    "services:payments-api",
    "services:payments-worker",
)
include(":libs:engine")
