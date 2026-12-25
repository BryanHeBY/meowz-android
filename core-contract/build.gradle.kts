plugins {
    id("com.android.library")
    kotlin("android")
    id("kotlin-parcelize")
    alias(libs.plugins.kotlin.serialization)
}

setupContract()

android {
    namespace = "io.github.bryanheby.meowz.android.contract"
}

dependencies {
    api(libs.kotlinx.coroutines.android)
    api(libs.okhttp)
    api(libs.kotlinx.serialization.json)
    api(libs.timber)
    coreLibraryDesugaring(libs.desugar)
    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
}
