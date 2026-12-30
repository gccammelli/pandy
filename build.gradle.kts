import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.kover) apply false
}

// Downloads what the unit tests need and nothing else, so that CI can try this part again: the tests' own libraries are
// otherwise first asked for when the tests start, and one refused download then fails the whole run.
subprojects {
    tasks.register("fetchTestLibraries") {
        val libraries = provider {
            configurations.getByName("debugUnitTestRuntimeClasspath").incoming
                .artifactView { componentFilter { it is ModuleComponentIdentifier } }.files
        }
        doLast { logger.lifecycle("${libraries.get().files.size} test libraries are here.") }
    }
}
