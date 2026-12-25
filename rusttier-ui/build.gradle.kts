import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

plugins {
    id("com.android.library")
    kotlin("android")
    alias(libs.plugins.compose.compiler)
}

setupCommon()

android {
    namespace = "org.rusttier.android.ui"
    buildFeatures.compose = true
}

// Generate Android's native vectors from the same paths the desktop embeds.
abstract class GenerateNavigationDrawables : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val svgDirectory: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val drawables = outputDirectory.dir("drawable").get().asFile
        drawables.deleteRecursively()
        drawables.mkdirs()
        val parser = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder()
        for (svg in svgDirectory.get().asFile.listFiles().orEmpty().filter { it.extension == "svg" }) {
            val icon = parser.parse(svg).documentElement
            val paths = (0 until icon.childNodes.length)
                .mapNotNull { icon.childNodes.item(it) as? Element }
            check(icon.tagName == "svg" && icon.getAttribute("viewBox") == "0 0 24 24" &&
                icon.getAttribute("fill") == "none" && icon.getAttribute("stroke") == "currentColor" &&
                paths.isNotEmpty() && paths.all { it.tagName == "path" && it.attributes.length == 1 && it.hasAttribute("d") }) {
                "Expected a 24 × 24 line icon containing only SVG paths in ${svg.name}"
            }
            drawables.resolve("ic_rusttier_tab_${svg.nameWithoutExtension}.xml").writeText(buildString {
                appendLine("""<vector xmlns:android="http://schemas.android.com/apk/res/android" """)
                appendLine("""    android:width="24dp" android:height="24dp" android:viewportWidth="24" android:viewportHeight="24">""")
                for (path in paths) {
                    appendLine("""    <path android:strokeColor="#FF000000" android:strokeWidth="${icon.getAttribute("stroke-width")}"""")
                    appendLine("""        android:strokeLineCap="${icon.getAttribute("stroke-linecap")}" android:strokeLineJoin="${icon.getAttribute("stroke-linejoin")}"""")
                    appendLine("""        android:pathData="${path.getAttribute("d")}" />""")
                }
                appendLine("</vector>")
            })
        }
    }
}

androidComponents.onVariants { variant ->
    val drawables = tasks.register<GenerateNavigationDrawables>(
        "generate${variant.name.replaceFirstChar(Char::uppercaseChar)}NavigationDrawables",
    ) {
        svgDirectory.set(layout.projectDirectory.dir("branding/navigation"))
    }
    variant.sources.res?.addGeneratedSourceDirectory(drawables, GenerateNavigationDrawables::outputDirectory)
}

dependencies {
    api(project(":rusttier-perapp"))
    api(platform(libs.compose.bom))
    api(libs.compose.foundation)
    api(libs.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
}
