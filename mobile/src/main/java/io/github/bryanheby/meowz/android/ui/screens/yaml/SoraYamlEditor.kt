package io.github.bryanheby.meowz.android.ui.screens.yaml

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import io.github.bryanheby.meowz.android.editor.SoraTextMateBootstrap
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.langs.textmate.TextMateColorScheme
import io.github.rosemoe.sora.langs.textmate.registry.ThemeRegistry
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.subscribeAlways

/** Recreate the view only for an explicit document replacement, never on ordinary typing. */
@Composable
fun SoraYamlEditor(
    document: YamlDocument,
    onContentChanged: (String) -> Unit,
    modifier: Modifier = Modifier,
    editable: Boolean = true,
    textSizeSp: Float = 14f,
) {
    val changed by rememberUpdatedState(onContentChanged)
    key(document) {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                SoraTextMateBootstrap.init(context.applicationContext)
                CodeEditor(context).apply {
                    colorScheme = TextMateColorScheme.create(ThemeRegistry.getInstance())
                    setEditorLanguage(SoraTextMateBootstrap.yamlLanguage())
                    setTextSize(textSizeSp)
                    setText(document.text)
                    document.selection?.let {
                        setSelectionRegion(it.line, it.column, it.endLine, it.endColumn)
                    }
                    isEditable = editable
                    subscribeAlways<ContentChangeEvent> { changed(text.toString()) }
                }
            },
            update = { it.isEditable = editable },
            onRelease = { editor ->
                document.selection = editor.cursor.run {
                    YamlDocument.Selection(leftLine, leftColumn, rightLine, rightColumn)
                }
                editor.release()
            },
        )
    }
}
