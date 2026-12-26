package io.github.bryanheby.meowz.android.ui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.bryanheby.meowz.android.ui.theme.meowzAndroid

/**
 * Keep the scrollable node's own bounds clear of both app bars. Padding the
 * contents of the scroller instead lets bring-into-view stop behind the bottom
 * navigation bar, where a tap would select a tab instead of the settings row.
 */
@Composable
internal fun SettingsScrollColumn(
    insets: PaddingValues,
    modifier: Modifier = Modifier,
    scroll: ScrollState = rememberScrollState(),
    bottomSpacing: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(modifier.fillMaxWidth().padding(insets)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(scroll)
                .padding(start = 16.dp, end = 16.dp, bottom = bottomSpacing),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}

/**
 * Every screen's outer shell. Painting the gradient here (rather than per
 * screen) is what makes it impossible to forget — the transparent Scaffold and
 * app bar let it show through.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MeowzAndroidScaffold(
    title: String,
    modifier: Modifier = Modifier,
    navigationIcon: @Composable () -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    opaqueTopBar: Boolean = false,
    content: @Composable (PaddingValues) -> Unit,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.meowzAndroid.screenBrush),
    ) {
        Scaffold(
            containerColor = Color.Transparent,
            // contentColorFor(Transparent) is Unspecified — pin onSurface so
            // default Text renders readable instead of black on dark.
            contentColor = MaterialTheme.colorScheme.onSurface,
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                TopAppBar(
                    title = { Text(title, style = MaterialTheme.typography.titleMedium) },
                    navigationIcon = navigationIcon,
                    actions = actions,
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = if (opaqueTopBar) MaterialTheme.colorScheme.background else Color.Transparent,
                        scrolledContainerColor = if (opaqueTopBar) MaterialTheme.colorScheme.background else Color.Transparent,
                    ),
                )
            },
            bottomBar = bottomBar,
            content = content,
        )
    }
}
