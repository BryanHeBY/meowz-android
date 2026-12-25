plugins {
    id("com.android.library")
    kotlin("android")
}

setupCommon()

android {
    namespace = "org.rusttier.android.sdkui"
}

dependencies {
    api(project(":core"))
    api(project(":rusttier-ui"))
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
    testImplementation(libs.kotlinx.coroutines.test)
}
