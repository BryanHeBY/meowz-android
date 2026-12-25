plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
rootProject.name = "meowz-android"
include(":core", ":mobile", ":rusttier-perapp", ":rusttier-ui", ":rusttier-sdk-ui")
