package com.wangzan101.mika.miniapp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.chat.ui.NavEntry
import com.wangzan101.mika.core.miniapp.MiniAppEntry
import com.wangzan101.mika.miniapp.MiniApps
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaShapes
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 侧栏里最多摆几个最近用过的小应用(后面跟「全部」)。 */
private const val SHOWN = 4

/**
 * 侧栏对话列表上方的小应用一行(设计稿 §8.4):最近用过的几个图标 + 「全部」;一个都没有时只是「小应用」一行文字,点了进列表页。
 * 总开关关着时什么都不显示。登记在侧栏打开([open])时、小应用的数据变了时在后台重读,不在组合里读盘。
 */
@Composable
fun MiniAppRow(open: Boolean, onAll: () -> Unit, onOpen: (String) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val mini = remember { MiniApps.get(context) }
    val changes by mini.changes.collectAsState()
    // null:总开关关着(或还没读过);读不出登记时当一个都没有
    val apps by produceState<List<MiniAppEntry>?>(null, open, changes) {
        if (!open) return@produceState
        value = withContext(Dispatchers.IO) {
            if (!mini.enabled()) null else runCatching { recent(mini.store.list()) }.getOrDefault(emptyList())
        }
    }
    val shown = apps ?: return
    if (shown.isEmpty()) {
        NavEntry(MikaIcons.Apps, stringResource(R.string.miniapp_flag_title), modifier.fillMaxWidth().testTag("drawer-miniapps"), onClick = onAll)
        return
    }
    Row(modifier.fillMaxWidth().testTag("drawer-miniapps"), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        shown.take(SHOWN).forEach { e ->
            Tile(e.name, "drawer-miniapp-${e.id}", { onOpen(e.id) }, Modifier.weight(1f)) {
                MiniAppIcon(e.id, e.name, e.version, TILE_ICON)
            }
        }
        repeat(SHOWN - shown.size.coerceAtMost(SHOWN)) { Box(Modifier.weight(1f)) }
        Tile(stringResource(R.string.miniapp_drawer_all), "drawer-miniapps-all", onAll, Modifier.weight(1f)) {
            val c = MikaTheme.colors
            Box(Modifier.size(TILE_ICON).clip(MikaShapes.Chip).background(c.fill), contentAlignment = Alignment.Center) {
                Icon(MikaIcons.Apps, null, Modifier.size(20.dp), tint = c.ink)
            }
        }
    }
}

/** 最近用过的在前(没用过的按建立时间),侧栏和列表页一个顺序。 */
internal fun recent(apps: List<MiniAppEntry>): List<MiniAppEntry> =
    apps.sortedWith(compareByDescending<MiniAppEntry> { it.usedMs }.thenByDescending { it.createdMs })

private val TILE_ICON = 36.dp

/** 一块:图标在上、名字在下,居中。 */
@Composable
private fun Tile(label: String, tag: String, onClick: () -> Unit, modifier: Modifier, icon: @Composable () -> Unit) {
    val c = MikaTheme.colors
    Column(
        modifier.clip(MikaShapes.Chip).clickable(role = Role.Button, onClickLabel = label, onClick = onClick).testTag(tag)
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        icon()
        Text(label, style = MikaType.Hint, color = c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp))
    }
}
