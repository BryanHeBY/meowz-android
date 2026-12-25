plugins {
    id("com.android.library")
    kotlin("android")
}

setupCommon()

android {
    namespace = "org.rusttier.android.perapp"
}

dependencies {
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
}
