package eu.kanade.tachiyomi.ui.browse.source.browse

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.AdaptiveSheet
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Close
import tachiyomi.core.common.preference.TriState
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.CollapsibleBox
import tachiyomi.presentation.core.components.HeadingItem
import tachiyomi.presentation.core.components.SelectItem
import tachiyomi.presentation.core.components.SortItem
import tachiyomi.presentation.core.components.TextItem
import tachiyomi.presentation.core.components.TriStateItem
import tachiyomi.presentation.core.components.material.Button
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun SourceFilterDialog(
    onDismissRequest: () -> Unit,
    filters: FilterList,
    onReset: () -> Unit,
    onFilter: () -> Unit,
    onUpdate: (FilterList) -> Unit,
) {
    val updateFilters = { onUpdate(filters) }
    var searchQuery by remember { mutableStateOf("") }
    val showFilterSearch = remember(filters) { countLeafFilters(filters) > 12 }
    val normalizedQuery = remember(searchQuery) { GenreFilterMatcher.normalizeGenre(searchQuery) }

    AdaptiveSheet(onDismissRequest = onDismissRequest) {
        LazyColumn {
            stickyHeader {
                Column(modifier = Modifier.background(MaterialTheme.colorScheme.background)) {
                    Row(
                        modifier = Modifier.padding(8.dp),
                    ) {
                        TextButton(
                            onClick = {
                                searchQuery = ""
                                onReset()
                            },
                        ) {
                            Text(
                                text = stringResource(MR.strings.action_reset),
                                style = LocalTextStyle.current.copy(
                                    color = MaterialTheme.colorScheme.primary,
                                ),
                            )
                        }

                        Spacer(modifier = Modifier.weight(1f))

                        Button(onClick = {
                            onFilter()
                            onDismissRequest()
                        }) {
                            Text(stringResource(MR.strings.action_filter))
                        }
                    }

                    if (showFilterSearch) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            placeholder = { Text(text = stringResource(MR.strings.filter_search_placeholder)) },
                            singleLine = true,
                            trailingIcon = if (searchQuery.isNotEmpty()) {
                                {
                                    IconButton(onClick = { searchQuery = "" }) {
                                        Icon(
                                            imageVector = MaterialSymbols.Rounded.Close,
                                            contentDescription = stringResource(MR.strings.action_reset),
                                        )
                                    }
                                }
                            } else {
                                null
                            },
                        )
                    }

                    HorizontalDivider()
                }
            }

            items(filters) {
                FilterItem(
                    filter = it,
                    searchQuery = normalizedQuery,
                    onUpdate = updateFilters,
                )
            }
        }
    }
}

private fun countLeafFilters(items: List<*>): Int {
    var count = 0
    for (item in items) {
        when (item) {
            is Filter.Group<*> -> count += countLeafFilters(item.state)
            is Filter<*> -> count++
        }
    }
    return count
}

private fun matchesFilterQuery(label: String, normalizedQuery: String): Boolean {
    if (normalizedQuery.isEmpty()) return true
    val normLabel = GenreFilterMatcher.normalizeGenre(label)
    return normLabel.contains(normalizedQuery) ||
        normLabel.replace(" ", "").contains(normalizedQuery.replace(" ", "")) ||
        GenreFilterMatcher.canonicalGenreKey(normLabel) == GenreFilterMatcher.canonicalGenreKey(normalizedQuery)
}

private fun filterMatchesQueryRecursive(filter: Filter<*>, normalizedQuery: String): Boolean {
    if (normalizedQuery.isEmpty()) return true
    return when (filter) {
        is Filter.Group<*> -> matchesFilterQuery(filter.name, normalizedQuery) ||
            filter.state.filterIsInstance<Filter<*>>().any { filterMatchesQueryRecursive(it, normalizedQuery) }
        is Filter.Select<*> -> matchesFilterQuery(filter.name, normalizedQuery) ||
            filter.values.any { matchesFilterQuery(GenreFilterMatcher.selectOptionLabel(it), normalizedQuery) }
        else -> matchesFilterQuery(filter.name, normalizedQuery)
    }
}

@Composable
private fun FilterItem(
    filter: Filter<*>,
    searchQuery: String,
    onUpdate: () -> Unit,
) {
    when (filter) {
        is Filter.Header -> {
            if (searchQuery.isEmpty()) {
                HeadingItem(filter.name)
            }
        }
        is Filter.Separator -> {
            if (searchQuery.isEmpty()) {
                HorizontalDivider()
            }
        }
        is Filter.CheckBox -> {
            if (matchesFilterQuery(filter.name, searchQuery)) {
                CheckboxItem(
                    label = filter.name,
                    checked = filter.state,
                ) {
                    filter.state = !filter.state
                    onUpdate()
                }
            }
        }
        is Filter.TriState -> {
            if (matchesFilterQuery(filter.name, searchQuery)) {
                TriStateItem(
                    label = filter.name,
                    state = filter.state.toTriStateFilter(),
                ) {
                    filter.state = filter.state.toTriStateFilter().next().toTriStateInt()
                    onUpdate()
                }
            }
        }
        is Filter.Text -> {
            if (matchesFilterQuery(filter.name, searchQuery)) {
                TextItem(
                    label = filter.name,
                    value = filter.state,
                ) {
                    filter.state = it
                    onUpdate()
                }
            }
        }
        is Filter.Select<*> -> {
            val anyOptionMatches = searchQuery.isEmpty() ||
                matchesFilterQuery(filter.name, searchQuery) ||
                filter.values.any { matchesFilterQuery(GenreFilterMatcher.selectOptionLabel(it), searchQuery) }
            if (anyOptionMatches) {
                SelectItem(
                    label = filter.name,
                    options = filter.values,
                    selectedIndex = filter.state,
                ) {
                    filter.state = it
                    onUpdate()
                }
            }
        }
        is Filter.Sort -> {
            if (searchQuery.isEmpty() || matchesFilterQuery(filter.name, searchQuery)) {
                CollapsibleBox(
                    heading = filter.name,
                ) {
                    Column {
                        filter.values.mapIndexed { index, item ->
                            val sortAscending = filter.state?.ascending
                                ?.takeIf { index == filter.state?.index }
                            SortItem(
                                label = item,
                                sortDescending = if (sortAscending != null) !sortAscending else null,
                                onClick = {
                                    val ascending = if (index == filter.state?.index) {
                                        !filter.state!!.ascending
                                    } else {
                                        filter.state?.ascending ?: true
                                    }
                                    filter.state = Filter.Sort.Selection(
                                        index = index,
                                        ascending = ascending,
                                    )
                                    onUpdate()
                                },
                            )
                        }
                    }
                }
            }
        }
        is Filter.Group<*> -> {
            val groupFilters = filter.state.filterIsInstance<Filter<*>>()
            val groupNameMatched = searchQuery.isEmpty() || matchesFilterQuery(filter.name, searchQuery)
            val matchingChildren = if (groupNameMatched) {
                groupFilters
            } else {
                groupFilters.filter { child -> filterMatchesQueryRecursive(child, searchQuery) }
            }
            if (matchingChildren.isNotEmpty() || searchQuery.isEmpty()) {
                if (searchQuery.isNotEmpty()) {
                    // When searching, show matching group items immediately expanded for instant access.
                    HeadingItem(filter.name)
                    Column {
                        val childQuery = if (groupNameMatched) "" else searchQuery
                        matchingChildren.forEach {
                            FilterItem(filter = it, searchQuery = childQuery, onUpdate = onUpdate)
                        }
                    }
                } else {
                    CollapsibleBox(
                        heading = filter.name,
                    ) {
                        Column {
                            groupFilters.forEach {
                                FilterItem(filter = it, searchQuery = "", onUpdate = onUpdate)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun Int.toTriStateFilter(): TriState {
    return when (this) {
        Filter.TriState.STATE_IGNORE -> TriState.DISABLED
        Filter.TriState.STATE_INCLUDE -> TriState.ENABLED_IS
        Filter.TriState.STATE_EXCLUDE -> TriState.ENABLED_NOT
        else -> TriState.DISABLED
    }
}

private fun TriState.toTriStateInt(): Int {
    return when (this) {
        TriState.DISABLED -> Filter.TriState.STATE_IGNORE
        TriState.ENABLED_IS -> Filter.TriState.STATE_INCLUDE
        TriState.ENABLED_NOT -> Filter.TriState.STATE_EXCLUDE
    }
}
