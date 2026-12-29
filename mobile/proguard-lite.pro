# Keep typed routes and their serializers, without rooting the SDK bridge in
# the same package. The APK verifier also checks DEX references and native code.
-keep,includedescriptorclasses class io.github.bryanheby.meowz.android.ui.nav.Dest$** { *; }
-checkdiscard class org.rusttier.**
-checkdiscard class io.github.bryanheby.meowz.android.ui.nav.RustTierUiDestination
-checkdiscard class io.github.bryanheby.meowz.android.ui.nav.ZeroTierDestination
