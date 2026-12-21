// Plain Java on purpose: no Spring, no database. PlainJavaTest fails the build if that changes.
dependencies {
    testImplementation(rootProject.libs.jqwik) // property-based tests (listed in the spec's stack)
}
