plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
rootProject.name = "meowz-android"
include(":core-contract", ":core", ":ksu-client", ":mobile")
