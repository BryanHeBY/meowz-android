# Navigation Compose resolves type-safe routes through kotlinx.serialization.
-keep,includedescriptorclasses class io.github.bryanheby.meowz.android.ui.nav.** { *; }
-keepclassmembers class io.github.bryanheby.meowz.android.ui.nav.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
