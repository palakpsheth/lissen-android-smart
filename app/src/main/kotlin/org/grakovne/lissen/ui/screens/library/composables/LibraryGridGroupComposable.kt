package org.grakovne.lissen.ui.screens.library.composables

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.paging.compose.LazyPagingItems
import coil3.ImageLoader
import org.grakovne.lissen.R
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.LibraryViewSettings
import org.grakovne.lissen.domain.LibraryViewType
import org.grakovne.lissen.domain.groupId
import org.grakovne.lissen.ui.navigation.AppNavigationService
import org.grakovne.lissen.viewmodel.LibraryGroupsState

/**
 * The group opened in the grid. Its books are not drawn inside its tile, as in the list, but after the whole row,
 * which ends at [rowEnd]: the library items from there on follow the books.
 */
data class GridExpansion(
  val groupId: String,
  val group: LibraryEntry,
  val index: Int,
  val column: Int,
  val rowEnd: Int,
  /** Lazy rows the expanded books take; each one is its own grid item. */
  val rows: Int = 0,
) {
  /** Header plus one item per row plus the closing divider. */
  val itemCount: Int
    get() = rows + 2
}

fun LazyPagingItems<LibraryEntry>.gridExpansion(
  groupId: String?,
  columns: Int,
  groups: LibraryGroupsState,
): GridExpansion? {
  groupId ?: return null
  // Found in the data, not remembered: a recreated screen keeps the expanded group but loses any remembered index.
  val index = itemSnapshotList.indexOfFirst { it?.groupId() == groupId }
  if (index < 0) return null
  val group = itemSnapshotList[index] ?: return null
  val column = index % columns
  val expansion = GridExpansion(groupId, group, index, column, rowEnd = minOf(index - column + columns, itemCount))
  return expansion.copy(rows = expansion.rowCount(groups, columns))
}

/** How many lazy rows the books of this group take, counting the loader as one. */
fun GridExpansion.rowCount(
  groups: LibraryGroupsState,
  columns: Int,
): Int {
  val count =
    when (val group = group) {
      is LibraryEntry.SeriesEntry,
      is LibraryEntry.AuthorEntry,
      is LibraryEntry.GenreEntry,
      is LibraryEntry.NarratorEntry,
      -> groups.books[groupId].orEmpty().size

      is LibraryEntry.PlaylistEntry -> group.items.size

      is LibraryEntry.BookEntry -> 0
    }
  if (count == 0) return if (groupId in groups.loading) 1 else 0
  return (count + columns - 1) / columns
}

fun LazyGridScope.expandedGroup(
  expansion: GridExpansion,
  columns: Int,
  groups: LibraryGroupsState,
  state: LazyGridState,
  reveal: GroupRevealState,
  imageLoader: ImageLoader,
  navController: AppNavigationService,
  onCollapse: () -> Unit,
  onBookLongClick: ((Book, LibraryEntry.SeriesEntry?) -> Unit)? = null,
) {
  val id = expansion.groupId

  stickyHeader(key = expansion.headerKey) { headerIndex ->
    val pinned by remember(state, headerIndex) { derivedStateOf { state.firstVisibleItemIndex >= headerIndex } }

    Box(Modifier.testTag("groupBar_$id").reveal(reveal)) {
      ExpandedGroupHeader(
        expansion = expansion,
        author = (expansion.group as? LibraryEntry.SeriesEntry)?.author,
        columns = columns,
        pinned = pinned,
        onCollapse = {
          // A second tap while the group is closing would re-open it: the toggle reads it as
          // collapsed already. Only the tile can reopen it intentionally.
          if (reveal.collapsingGroupId != expansion.groupId) {
            state.scrollBackToGroup(expansion)
            onCollapse()
          }
        },
      )
    }
  }

  // One lazy item per row: a whole group in one item composes every cover, even off screen.
  repeat(expansion.rows) { row ->
    item(key = expansion.rowKey(row), span = { GridItemSpan(maxLineSpan) }) {
      val tag = if (row == 0) Modifier.testTag("groupBooks_$id") else Modifier
      Column(tag.reveal(reveal).animateContentSize()) {
        ExpandedGroupRow(expansion, groups, columns, row, imageLoader, navController, onBookLongClick)
      }
    }
  }

  item(key = expansion.dividerKey, span = { GridItemSpan(maxLineSpan) }) {
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
  }

  // Ends the sticky header at the group boundary.
  stickyHeader(key = expansion.endKey) { Spacer(Modifier) }
}

/** After closing from a pinned header, brings back the tile the group was opened from. */
fun LazyGridState.scrollBackToGroup(expansion: GridExpansion) {
  val header = layoutInfo.visibleItemsInfo.firstOrNull { it.key == expansion.headerKey } ?: return
  if (firstVisibleItemIndex >= header.index) {
    requestScrollToItem(header.index - (expansion.rowEnd - expansion.index))
  }
}

/**
 * Opening a group closes the open one. When that one is above the tapped tile its items go away,
 * so the tile is held at its spot on screen: nothing moves under the finger.
 */
fun LazyGridState.keepTileInPlace(
  tileKey: Any,
  index: Int,
  expansion: GridExpansion?,
) {
  if (expansion == null || index < expansion.rowEnd) return
  val tile = layoutInfo.visibleItemsInfo.firstOrNull { it.key == tileKey } ?: return
  requestScrollToItem(tile.index - expansion.itemCount, -tile.offset.y)
}

private val GridExpansion.headerKey: String
  get() = "group_header_$groupId"

private fun GridExpansion.rowKey(row: Int): String = "group_row_${groupId}_$row"

private val GridExpansion.dividerKey: String
  get() = "group_divider_$groupId"

private val GridExpansion.endKey: String
  get() = "group_end_$groupId"

@Composable
private fun ExpandedGroupRow(
  expansion: GridExpansion,
  groups: LibraryGroupsState,
  columns: Int,
  row: Int,
  imageLoader: ImageLoader,
  navController: AppNavigationService,
  onBookLongClick: ((Book, LibraryEntry.SeriesEntry?) -> Unit)? = null,
) {
  val books = groups.books[expansion.groupId].orEmpty()
  val loading = expansion.groupId in groups.loading
  val grid = LibraryViewSettings(type = LibraryViewType.GRID)

  if (loading && books.isEmpty() && row == 0) {
    GroupItems(loading = true, items = emptyList<Any>()) {}
    return
  }

  when (val group = expansion.group) {
    is LibraryEntry.SeriesEntry -> {
      LibraryGridRows(columns) {
        SeriesBooks(
          series = group,
          books = books.row(row, columns),
          imageLoader = imageLoader,
          navController = navController,
          viewSettings = grid,
          onBookLongClick = onBookLongClick?.let { handler -> { book -> handler(book, group) } },
        )
      }
    }

    is LibraryEntry.AuthorEntry -> {
      LibraryGridRows(columns) {
        GroupBooks(
          books = books.row(row, columns),
          imageLoader = imageLoader,
          navController = navController,
          grouping = LibraryGrouping.AUTHOR,
          viewSettings = grid,
          onBookLongClick = onBookLongClick?.let { handler -> { book -> handler(book, null) } },
        )
      }
    }

    is LibraryEntry.GenreEntry -> {
      LibraryGridRows(columns) {
        GroupBooks(
          books = books.row(row, columns),
          imageLoader = imageLoader,
          navController = navController,
          viewSettings = grid,
          onBookLongClick = onBookLongClick?.let { handler -> { book -> handler(book, null) } },
        )
      }
    }

    is LibraryEntry.NarratorEntry -> {
      LibraryGridRows(columns) {
        GroupBooks(
          books = books.row(row, columns),
          imageLoader = imageLoader,
          navController = navController,
          viewSettings = grid,
          onBookLongClick = onBookLongClick?.let { handler -> { book -> handler(book, null) } },
        )
      }
    }

    is LibraryEntry.PlaylistEntry -> {
      LibraryGridRows(columns) { PlaylistItems(group.items.row(row, columns), imageLoader, navController, grid) }
    }

    is LibraryEntry.BookEntry -> {
      Unit
    }
  }
}

private fun <T> List<T>.row(
  row: Int,
  columns: Int,
): List<T> = drop(row * columns).take(columns)

@Composable
private fun ExpandedGroupHeader(
  expansion: GridExpansion,
  author: String?,
  columns: Int,
  pinned: Boolean,
  onCollapse: () -> Unit,
) {
  val background = MaterialTheme.colorScheme.background

  Box(
    modifier =
      Modifier
        .fillMaxWidth()
        .background(background)
        .clickable(role = Role.Button, onClick = onCollapse)
        .testTag("collapseGroup_${expansion.groupId}")
        .heightIn(min = 48.dp),
    contentAlignment = Alignment.Center,
  ) {
    if (!pinned) HorizontalDivider()

    Row(
      modifier =
        when {
          pinned -> Modifier.fillMaxWidth().padding(LibraryGridItemPadding)
          else -> Modifier.centerOnColumn(expansion.column, columns)
        },
      verticalAlignment = Alignment.CenterVertically,
    ) {
      // Once pinned, the header names the group whose tile has scrolled away.
      if (pinned) {
        Column(Modifier.weight(1f)) {
          LibraryGridLabel(expansion.group.title(), author)
        }
      }

      Row(
        modifier = Modifier.background(background).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Icon(Icons.Outlined.ExpandLess, contentDescription = null, modifier = Modifier.size(18.dp))
        Text(stringResource(R.string.library_grid_collapse), style = MaterialTheme.typography.labelMedium)
      }
    }
  }
}

private fun LibraryEntry.title(): String =
  when (this) {
    is LibraryEntry.SeriesEntry -> title
    is LibraryEntry.AuthorEntry -> name
    is LibraryEntry.GenreEntry -> name
    is LibraryEntry.NarratorEntry -> name
    is LibraryEntry.PlaylistEntry -> name
    is LibraryEntry.BookEntry -> book.title
  }

/** Centres the label under the opened tile's column, on top of the divider line. */
private fun Modifier.centerOnColumn(
  column: Int,
  columns: Int,
): Modifier =
  layout { measurable, constraints ->
    val label = measurable.measure(constraints)
    val gap = LibraryGridSpacing.roundToPx()
    val pitch = (constraints.maxWidth + gap).toFloat() / columns
    val start = ((column + 0.5f) * pitch - (gap + label.width) / 2).toInt()
    layout(constraints.maxWidth, label.height) {
      label.placeRelative(start.coerceIn(0, constraints.maxWidth - label.width), 0)
    }
  }
