/*
 * TrackerControl is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package net.kollnig.missioncontrol.ui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.kollnig.missioncontrol.R

private val TrackerContentStartPadding = 44.dp
private val GroupBottom = RoundedCornerShape(bottomStart = 16.dp, bottomEnd = 16.dp)

@Composable
private fun rowSurface() = if (MaterialTheme.colorScheme.background.luminance() > 0.5f)
    Color.White else MaterialTheme.colorScheme.surfaceVariant

/** Immutable presentation state calculated by the Java tracker controller. */
data class TrackersScreenModel(
    val browserWarning: Boolean,
    val appStateTitle: String,
    val appStateValue: String?,
    val appStateHint: String,
    val appStateHintAccent: Boolean,
    val librarySummary: String,
    val rows: List<TrackersRow>,
    /** True while the tracker query runs; drives the pull-to-refresh spinner. */
    val isRefreshing: Boolean = false
)

/** Immutable row data; policy and persistence decisions stay in Java. */
sealed interface TrackersRow {
    val key: String

    data class Section(
        override val key: String,
        val categoryName: String,
        val title: String,
        val lastContact: String?,
        val explainer: String?,
        val switchChecked: Boolean,
        val switchEnabled: Boolean,
        val switchDescription: String
    ) : TrackersRow

    data class Company(
        override val key: String,
        val blockingKey: String,
        val name: String,
        val lastSeen: String?,
        val status: String,
        val statusBlocked: Boolean,
        val expanded: Boolean,
        val hosts: String,
        val uncertain: Boolean,
        val showBlockSwitch: Boolean,
        val blockSwitchLabel: String,
        val blockSwitchEnabled: Boolean,
        val sharedIpNote: String?,
        val showDivider: Boolean,
        val expandedDescription: String,
        val collapsedDescription: String
    ) : TrackersRow

    data class ShowMore(
        override val key: String,
        val text: String,
        val categoryName: String
    ) : TrackersRow
}

/** Callbacks for actions whose implementation remains in TrackersFragment. */
interface TrackersScreenCallbacks {
    fun onAppStateClick()
    fun onLibrariesClick()
    fun onSectionToggle(categoryName: String, checked: Boolean)
    fun onCompanyClick(blockingKey: String)
    fun onCompanyToggle(blockingKey: String, checked: Boolean)
    fun onShowMore(categoryName: String)

    /** Pull-to-refresh gesture; re-runs the tracker query for this app. */
    fun onRefresh()
}

/** Handle used by Java to update Compose without moving data/lifecycle logic. */
class TrackersScreenController internal constructor(
    private val state: MutableState<TrackersScreenModel>
) {
    fun update(model: TrackersScreenModel) {
        state.value = model
    }
}

/** Java-facing entry point for the incrementally migrated Trackers tab. */
object TrackersScreen {
    @JvmStatic
    fun install(
        composeView: ComposeView,
        initialModel: TrackersScreenModel,
        callbacks: TrackersScreenCallbacks
    ): TrackersScreenController {
        val state = mutableStateOf(initialModel)
        composeView.setViewCompositionStrategy(
            ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed
        )
        composeView.setContent {
            TrackerControlTheme {
                TrackersScreenContent(state.value, callbacks)
            }
        }
        return TrackersScreenController(state)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TrackersScreenContent(
    model: TrackersScreenModel,
    callbacks: TrackersScreenCallbacks
) {
    // isRefreshing also covers the initial async tracker query, which is what
    // the pre-Compose SwipeRefreshLayout spinner reported.
    PullToRefreshBox(
        isRefreshing = model.isRefreshing,
        onRefresh = callbacks::onRefresh,
        modifier = Modifier
            .fillMaxSize()
    ) {
        TrackersList(model, callbacks)
    }
}

@Composable
private fun TrackersList(
    model: TrackersScreenModel,
    callbacks: TrackersScreenCallbacks
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(if (MaterialTheme.colorScheme.background.luminance() > 0.5f) Color(0xFFF3F5F6) else MaterialTheme.colorScheme.background)
    ) {
        item(key = "header") {
            TrackersHeader(
                model = model,
                onAppStateClick = callbacks::onAppStateClick,
                onLibrariesClick = callbacks::onLibrariesClick
            )
        }
        items(model.rows, key = { it.key }) { row ->
            when (row) {
                is TrackersRow.Section -> TrackerSectionRow(
                    row = row,
                    onToggle = { checked -> callbacks.onSectionToggle(row.categoryName, checked) }
                )

                is TrackersRow.Company -> TrackerCompanyRow(
                    row = row,
                    onClick = { callbacks.onCompanyClick(row.blockingKey) },
                    onToggle = { checked -> callbacks.onCompanyToggle(row.blockingKey, checked) }
                )

                is TrackersRow.ShowMore -> TrackerShowMoreRow(
                    row = row,
                    onClick = { callbacks.onShowMore(row.categoryName) }
                )
            }
        }
    }
}

@Composable
private fun TrackersHeader(
    model: TrackersScreenModel,
    onAppStateClick: () -> Unit,
    onLibrariesClick: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (model.browserWarning) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 16.dp)
            ) {
                Text(
                    text = androidx.compose.ui.res.stringResource(R.string.browsers_not_supported),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { heading() },
                    color = MaterialTheme.colorScheme.onBackground,
                    fontSize = 24.sp
                )
                Text(
                    text = androidx.compose.ui.res.stringResource(R.string.browsers_not_supported_explanation),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 14.sp
                )
            }
        }

        val help = rememberSaveable { mutableStateOf(false) }
        val helpState = androidx.compose.ui.res.stringResource(
            if (help.value) R.string.feed_company_expanded else R.string.feed_company_collapsed
        )
        Row(
            modifier = Modifier.fillMaxWidth()
                .clickable(role = Role.Button) { help.value = !help.value }
                .semantics { stateDescription = helpState }
                .padding(horizontal = 20.dp)
                .heightIn(min = 52.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = androidx.compose.ui.res.stringResource(R.string.block_tracking),
                modifier = Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground,
                fontWeight = FontWeight.SemiBold
            )
            Icon(
                painterResource(R.drawable.ic_tracker_info),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(21.dp)
            )
        }
        if (help.value) {
            Text(
                text = androidx.compose.ui.res.stringResource(R.string.block_tracking_description),
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium
            )
        }
        Column(
            modifier = Modifier.padding(horizontal = 12.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(rowSurface())
        ) {
            TrackerSummaryRow(
                title = model.appStateTitle,
                value = model.appStateValue,
                hint = model.appStateHint,
                hintColour = if (model.appStateHintAccent) {
                    colorResource(R.color.colorAccent)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                onClick = onAppStateClick
            )
            HeaderDivider()
            TrackerSummaryRow(
                title = androidx.compose.ui.res.stringResource(R.string.libraries_row_heading),
                value = model.librarySummary,
                hint = null,
                hintColour = MaterialTheme.colorScheme.onSurface,
                onClick = onLibrariesClick
            )
        }
    }
}

@Composable
private fun TrackerSummaryRow(
    title: String,
    value: String?,
    hint: String?,
    hintColour: Color,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClick = onClick)
            .semantics { role = Role.Button }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = MaterialTheme.colorScheme.onBackground,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold
            )
            if (!value.isNullOrEmpty()) {
                Text(
                    text = value,
                    modifier = Modifier.padding(top = 2.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp
                )
            }
            if (!hint.isNullOrEmpty()) {
                Text(
                    text = hint,
                    modifier = Modifier.padding(top = 2.dp),
                    color = hintColour,
                    fontSize = 12.sp
                )
            }
        }
        Icon(
            painter = painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            modifier = Modifier
                .padding(start = 8.dp)
                .size(24.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun HeaderDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
        thickness = 1.dp
    )
}

@Composable
private fun TrackerSectionRow(
    row: TrackersRow.Section,
    onToggle: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 12.dp)
            .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
            .background(rowSurface())
            .background(MaterialTheme.colorScheme.secondary.copy(alpha = 0.07f))
            .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = row.title,
                modifier = Modifier.semantics { heading(); contentDescription = row.title },
                color = MaterialTheme.colorScheme.secondary,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            if (!row.lastContact.isNullOrEmpty()) {
                Text(
                    text = row.lastContact,
                    modifier = Modifier.padding(top = 2.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (!row.explainer.isNullOrEmpty()) {
                Text(
                    text = row.explainer,
                    modifier = Modifier.padding(top = 2.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        TrackerSwitch(
            checked = row.switchChecked,
            category = true,
            enabled = row.switchEnabled,
            contentDescription = row.switchDescription,
            onCheckedChange = onToggle
        )
    }
}

@Composable
private fun TrackerCompanyRow(
    row: TrackersRow.Company,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .clip(if (row.showDivider) RectangleShape else GroupBottom)
            .background(rowSurface())
            .clickable(onClick = onClick)
            .semantics {
                stateDescription = if (row.expanded) row.expandedDescription else row.collapsedDescription
            }
            .padding(end = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, top = 5.dp, bottom = 5.dp).heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = painterResource(if (row.expanded) {
                    R.drawable.ic_expand_less_black_24dp
                } else {
                    R.drawable.ic_expand_more_black_24dp
                }),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.outline
            )
            Column(
                modifier = Modifier.weight(1f).padding(start = 12.dp, end = 12.dp)
            ) {
                Text(
                    text = row.name,
                    color = MaterialTheme.colorScheme.onBackground,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = listOfNotNull(row.status, row.lastSeen?.takeIf { it.isNotBlank() }).joinToString("  ·  "),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (row.showBlockSwitch) {
                TrackerSwitch(
                    checked = row.statusBlocked,
                    enabled = row.blockSwitchEnabled,
                    contentDescription = row.blockSwitchLabel,
                    onCheckedChange = onToggle
                )
            }
        }

        if (row.expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = TrackerContentStartPadding, end = 12.dp, bottom = 12.dp)
            ) {
                Text(
                    text = row.hosts,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (row.uncertain) {
                    Text(
                        text = androidx.compose.ui.res.stringResource(R.string.uncertain_entry),
                        modifier = Modifier.padding(top = 8.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Normal,
                        fontStyle = FontStyle.Italic
                    )
                }
                if (!row.sharedIpNote.isNullOrEmpty()) {
                    Text(
                        text = row.sharedIpNote,
                        modifier = Modifier.padding(top = 8.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        if (row.showDivider) {
            HorizontalDivider(
                modifier = Modifier.padding(start = TrackerContentStartPadding, end = 8.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                thickness = 1.dp
            )
        }
    }
}

@Composable
private fun TrackerSwitch(
    checked: Boolean,
    enabled: Boolean,
    contentDescription: String,
    onCheckedChange: (Boolean) -> Unit,
    category: Boolean = false
) {
    // Scale only the visual control. The whole target remains at least 48 dp.
    Box(
        modifier = Modifier
            .size(width = 52.dp, height = 48.dp)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center
    ) {
        Switch(
            modifier = Modifier.scale(if (category) 0.78f else 0.65f),
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.onSecondary,
                checkedTrackColor = MaterialTheme.colorScheme.secondary,
                uncheckedThumbColor = rowSurface(),
                uncheckedTrackColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.44f),
                uncheckedBorderColor = Color.Transparent
            )
        )
    }
}

@Composable
private fun TrackerShowMoreRow(
    row: TrackersRow.ShowMore,
    onClick: () -> Unit
) {
    Text(
        text = row.text,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .clip(GroupBottom)
            .background(rowSurface())
            .heightIn(min = 48.dp)
            .clickable(onClick = onClick)
            .padding(start = TrackerContentStartPadding, end = 16.dp, top = 12.dp, bottom = 12.dp),
        color = MaterialTheme.colorScheme.primary
    )
}

@Preview(showBackground = true)
@Composable
private fun TrackersScreenPreview() {
    TrackerControlTheme {
        TrackersScreenContent(
            model = TrackersScreenModel(
                browserWarning = false,
                appStateTitle = "Protection",
                appStateValue = "Protected",
                appStateHint = "Tap to change protection",
                appStateHintAccent = true,
                librarySummary = "2 libraries detected",
                rows = listOf(
                    TrackersRow.Section(
                        key = "analytics",
                        categoryName = "Analytics",
                        title = "Analytics",
                        lastContact = "Last contact 3 minutes ago",
                        explainer = null,
                        switchChecked = true,
                        switchEnabled = true,
                        switchDescription = "Toggle blocking Analytics"
                    ),
                    TrackersRow.Company(
                        key = "example",
                        blockingKey = "example",
                        name = "Example Analytics",
                        lastSeen = "3 minutes ago",
                        status = "Blocked",
                        statusBlocked = true,
                        expanded = false,
                        hosts = "tracker.example",
                        uncertain = false,
                        showBlockSwitch = true,
                        blockSwitchLabel = "Block Example Analytics",
                        blockSwitchEnabled = true,
                        sharedIpNote = null,
                        showDivider = false,
                        expandedDescription = "Collapse Example Analytics",
                        collapsedDescription = "Expand Example Analytics"
                    )
                )
            ),
            callbacks = NoOpTrackersCallbacks
        )
    }
}

private object NoOpTrackersCallbacks : TrackersScreenCallbacks {
    override fun onAppStateClick() = Unit
    override fun onLibrariesClick() = Unit
    override fun onSectionToggle(categoryName: String, checked: Boolean) = Unit
    override fun onCompanyClick(blockingKey: String) = Unit
    override fun onCompanyToggle(blockingKey: String, checked: Boolean) = Unit
    override fun onShowMore(categoryName: String) = Unit
    override fun onRefresh() = Unit
}
