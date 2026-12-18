package io.legado.app.ui.main

import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookGroup
import io.legado.app.ui.bookshelf.BookshelfViewModel

// 仅悬浮底栏所在的主页面有值，列表末项可完整滚出遮挡区。
internal val LocalFloatingBarInset = staticCompositionLocalOf { 0.dp }

/** 由宿主按需替换主界面组件，导航和书架数据仍由共享层持有。 */
internal val LocalNativeMainUi = staticCompositionLocalOf<NativeMainUi?> { null }

internal interface NativeMainUi {
    @Composable
    fun BottomBar(tags: List<String>, selected: Int, select: (Int) -> Unit,
                  reselect: (String) -> Unit, iconSize: Int, height: Int, labelMode: Int)

    @Composable
    fun Shelf(viewModel: BookshelfViewModel, modifier: Modifier, showCount: Boolean,
              gotoTop: Int, open: (Book) -> Unit, info: (Book) -> Unit,
              edit: (BookGroup) -> Unit, actions: @Composable RowScope.() -> Unit)

    suspend fun scanSource(): String?
}
