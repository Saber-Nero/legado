package io.legado.app

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.interop.ArkUIView2
import androidx.compose.ui.unit.dp
import io.legado.app.constant.BottomNavTag
import io.legado.app.constant.PreferKey
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookGroup
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.ui.bookshelf.BookshelfTopBarContainer
import io.legado.app.ui.bookshelf.BookshelfViewModel
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.main.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal object OhosMainUi : NativeMainUi {
    private const val COMMAND = 0
    private const val TABS = 1
    private const val SHELF = 2
    var send: ((String, Int) -> Boolean)? = null
    var back: (() -> Boolean)? = null
    private var navigation: ((String) -> Unit)? = null
    private var shelf: ((String, String) -> Unit)? = null
    private var scan: CompletableDeferred<String?>? = null

    // 来自 ArkUI 主线程。只接受当前页面仍在展示的分组和书籍。
    fun event(value: String) {
        val key = value.substringAfter(':', "")
        when (val action = value.substringBefore(':')) {
            "back" -> back?.invoke()
            "tab" -> navigation?.invoke(key)
            "scan" -> scan?.complete(key.trim().ifBlank { null })
            else -> shelf?.invoke(action, key)
        }
    }

    override suspend fun scanSource(): String? {
        val dispatch = send ?: return null
        if (scan != null) return null
        val pending = CompletableDeferred<String?>()
        scan = pending
        return try {
            if (!dispatch("scan", COMMAND)) return null
            pending.await()
        } finally {
            if (scan === pending) scan = null
        }
    }

    private fun Color.hex() = "#" + toArgb().toUInt().toString(16).padStart(8, '0')

    @Composable
    override fun BottomBar(tags: List<String>, selected: Int, select: (Int) -> Unit,
                           reselect: (String) -> Unit, iconSize: Int, height: Int, labelMode: Int) {
        val colors = rememberMainNavColors()
        DisposableEffect(Unit) { onDispose { navigation = null } }
        SideEffect {
            navigation = { tag ->
                val index = tags.indexOf(tag)
                if (index >= 0) {
                    if (index == selected) reselect(tag) else select(index)
                }
            }
        }
        // 让 HDS 背板覆盖手势区，仅胶囊本身避开系统导航条。
        val safeBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        LaunchedEffect(tags, selected, colors, iconSize, labelMode, height, safeBottom) {
            send?.invoke(buildJsonObject {
                put("accent", colors.accent.hex())
                put("text", colors.item.hex())
                put("size", iconSize)
                put("height", height - 24)
                put("safeBottom", safeBottom.value)
                put("bar", colors.bar.hex())
                putJsonArray("tabs") {
                    tags.forEachIndexed { i, tag ->
                        addJsonObject {
                            put("id", tag)
                            put("title", when (tag) {
                                BottomNavTag.HOME -> "首页"
                                BottomNavTag.BOOKSHELF -> "书架"
                                BottomNavTag.DISCOVERY -> "发现"
                                else -> "我的"
                            })
                            put("selected", i == selected)
                            put("label", showNavLabel(labelMode, i == selected, tags.size))
                        }
                    }
                }
            }.toString(), TABS)
        }
        ArkUIView2(name = "legadoTabs", modifier = Modifier.fillMaxWidth().height(height.dp + safeBottom),
            background = Color.Transparent, interactive = true)
    }

    @Composable
    override fun Shelf(viewModel: BookshelfViewModel, modifier: Modifier, showCount: Boolean,
                       gotoTop: Int, open: (Book) -> Unit, info: (Book) -> Unit,
                       edit: (BookGroup) -> Unit, actions: @Composable RowScope.() -> Unit) {
        val groups by viewModel.bookGroups.collectAsState()
        val id by viewModel.currentGroupId.collectAsState()
        val cache by viewModel.booksCache.collectAsState()
        val books = cache[id].orEmpty()
        val refreshing by viewModel.isRefreshing.collectAsState()
        var restored by rememberSaveable { mutableStateOf(false) }
        LaunchedEffect(groups) {
            if (groups.isNotEmpty() && !restored) {
                restored = true
                groups.getOrNull(AppConfigProviders.get().saveTabPosition)?.let { viewModel.selectGroup(it.groupId) }
            }
        }
        DisposableEffect(viewModel, id) {
            viewModel.onGroupPageComposed(id)
            onDispose { viewModel.onGroupPageDisposed(id) }
        }
        DisposableEffect(Unit) { onDispose { shelf = null } }
        SideEffect {
            shelf = { action, key ->
                when (action) {
                    "group", "edit" -> groups.firstOrNull { it.groupId.toString() == key }?.let {
                        if (action == "edit") edit(it) else {
                            viewModel.selectGroup(it.groupId)
                            PreferenceProviders.get().putInt(PreferKey.saveTabPosition, groups.indexOf(it))
                        }
                    }
                    "open" -> books.firstOrNull { it.bookUrl == key }?.let(open)
                    "info" -> books.firstOrNull { it.bookUrl == key }?.let(info)
                    "refresh" -> viewModel.upToc()
                }
            }
        }
        val colors = AppTheme.colors
        val accent = colors.accent.hex()
        val text = colors.primaryText.hex()
        val inset = LocalFloatingBarInset.current.value
        LaunchedEffect(groups, id, cache, showCount, gotoTop, refreshing, accent, text, inset) {
            val json = withContext(Dispatchers.Default) {
                buildJsonObject {
                    put("accent", accent)
                    put("text", text)
                    put("group", id.toString())
                    put("inset", inset)
                    put("top", gotoTop)
                    put("refreshing", refreshing)
                    putJsonArray("groups") {
                        groups.forEach { g ->
                            addJsonObject {
                                put("id", g.groupId.toString())
                                put("title", g.groupName + if (showCount) "(${cache[g.groupId]?.size ?: ".."})" else "")
                            }
                        }
                    }
                    putJsonArray("books") {
                        books.forEach { b ->
                            addJsonObject {
                                put("id", b.bookUrl)
                                put("title", b.name)
                                put("author", b.author)
                                put("chapter", b.durChapterTitle ?: b.latestChapterTitle.orEmpty())
                                val url = b.customCoverUrl ?: b.coverUrl.orEmpty()
                                put("cover", url.takeIf { it.startsWith("https://") || it.startsWith("http://") }.orEmpty())
                            }
                        }
                    }
                }.toString()
            }
            send?.invoke(json, SHELF)
        }
        Column(modifier.fillMaxSize()) {
            BookshelfTopBarContainer(actions) {
                ArkUIView2(name = "legadoGroups", modifier = Modifier.weight(1f).height(48.dp),
                    background = Color.Transparent, interactive = true)
            }
            ArkUIView2(name = "legadoShelf", modifier = Modifier.fillMaxSize(),
                background = Color.Transparent, interactive = true)
        }
    }
}
