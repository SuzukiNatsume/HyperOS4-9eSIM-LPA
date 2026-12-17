@file:JvmName("InfoPageScreen")

package io.github.local.esimh4probe

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.local.esimh4ui.AppMiuixTheme
import io.github.local.esimh4ui.MiuixCard
import io.github.local.esimh4ui.MiuixInfoLine
import io.github.local.esimh4ui.MiuixPage
import io.github.local.esimh4ui.ThemeConfig
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

/** What an [InfoPageActivity] shows in the Miuix style; the activity writes it on the UI thread. */
class InfoPageState {
    /** Null until the page has been read for the first time. */
    var sections by mutableStateOf<List<InfoPageActivity.Section>?>(null)
    var refreshing by mutableStateOf(false)
}

/** The Miuix style of every [InfoPageActivity], with Miuix's pull to refresh. */
fun setInfoPageContent(activity: InfoPageActivity, state: InfoPageState) {
    activity.setContent {
        val controller = remember {
            ThemeController(if (ThemeConfig.dynamicColor) ColorSchemeMode.MonetSystem else ColorSchemeMode.System)
        }
        AppMiuixTheme(controller = controller) {
            val ok = Color(activity.paletteColors().success)
            val bad = Color(activity.paletteColors().error)
            val sections = state.sections
            MiuixPage(
                title = activity.pageTitle(),
                onBack = { activity.finish() },
                bottomPadding = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding(),
                isRefreshing = state.refreshing,
                onRefresh = { activity.refresh(true) },
            ) {
                if (sections == null) {
                    item(key = "reading") { SmallTitle(text = stringResource(R.string.info_reading)) }
                }
                sections?.forEachIndexed { index, section ->
                    item(key = "title$index") { SmallTitle(text = section.title) }
                    item(key = "card$index") {
                        MiuixCard {
                            section.note?.let { note ->
                                Text(
                                    text = note,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    fontSize = 14.sp,
                                )
                            }
                            for (line in section.lines) {
                                MiuixInfoLine(
                                    label = line.label,
                                    value = line.value,
                                    valueColor = line.ok?.let { if (it) ok else bad },
                                    mono = line.mono,
                                )
                            }
                            for (action in section.actions) {
                                TextButton(
                                    text = action.label,
                                    onClick = { action.onClick.run() },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
