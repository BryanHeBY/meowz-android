plugins {
    id("com.android.library")
    kotlin("android")
    alias(libs.plugins.kotlin.serialization)
}

setupContract()

android {
    namespace = "io.github.bryanheby.meowz.android.ksuclient"
}

dependencies {
    api(project(":core-contract"))
    coreLibraryDesugaring(libs.desugar)
    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
}
