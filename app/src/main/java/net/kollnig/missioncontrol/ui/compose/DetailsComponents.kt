/*
 * TrackerControl is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * TrackerControl is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with TrackerControl. If not, see <http://www.gnu.org/licenses/>.
 */
package net.kollnig.missioncontrol.ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import net.kollnig.missioncontrol.R

// DECISION: these are content-only primitives; Java/View hosts retain navigation
// and window-inset ownership while the details screens migrate incrementally.

/** Material's margin for compact windows. Cards and section headings share this edge. */
internal val ScreenMargin = 16.dp

/** Scrolls content behind the gesture bar, but lets the last row rest above it. */
@Composable
internal fun screenContentPadding(top: Dp = 0.dp) = PaddingValues(
    top = top,
    bottom = 16.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
)

/** For screens whose host does not pad the sides: keeps rows clear of a camera cutout. */
@Composable
internal fun Modifier.horizontalSafeArea() =
    windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))

internal val GroupBottom = RoundedCornerShape(bottomStart = 16.dp, bottomEnd = 16.dp)

@Composable
internal fun screenBackground() = colorResource(R.color.screen_background)

@Composable
internal fun rowSurface() = colorResource(R.color.row_surface)

/** Adjacent lazy-list items share a surface without losing individual keys or click targets. */
@Composable
internal fun Modifier.groupRow(first: Boolean = true, last: Boolean = true): Modifier {
    val top = if (first) 16.dp else 0.dp
    val bottom = if (last) 16.dp else 0.dp
    return padding(horizontal = ScreenMargin)
        .clip(RoundedCornerShape(top, top, bottom, bottom))
        .background(rowSurface())
}

/**
 * Smaller than a Material switch on purpose: the size shows the hierarchy, with a category
 * above its rows. Only the visual is scaled; the touch target stays at least 48 dp.
 */
@Composable
internal fun CompactSwitch(
    checked: Boolean,
    enabled: Boolean,
    contentDescription: String,
    onCheckedChange: (Boolean) -> Unit,
    blocksWhenChecked: Boolean,
    modifier: Modifier = Modifier,
    category: Boolean = false
) {
    Box(
        modifier = modifier
            .size(width = 52.dp, height = 48.dp)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center
    ) {
        val scheme = MaterialTheme.colorScheme
        Switch(
            modifier = Modifier.scale(if (category) 0.78f else 0.65f),
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = if (blocksWhenChecked) scheme.onError else scheme.onSecondary,
                checkedTrackColor = if (blocksWhenChecked) scheme.error else scheme.secondary
            )
        )
    }
}

@Composable
fun DetailsSectionHeading(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp)
            .semantics { heading() },
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface
    )
}

/** A full-width, left-aligned text action with a Material button role. */
@Composable
fun DetailsTextAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Text(
            text = text,
            modifier = Modifier.fillMaxWidth(),
            textAlign = TextAlign.Start
        )
    }
}

/** A left-aligned light action for an operation in a detail section. */
@Composable
fun DetailsPrimaryAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
        modifier = modifier.fillMaxWidth().heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
    ) {
        Text(text = text, modifier = Modifier.weight(1f), textAlign = TextAlign.Start)
        Icon(
            painter = painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.outline,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
internal fun SummaryMetrics(metrics: List<Pair<String, String>>) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 4.dp)) {
        // Switch to label/value rows before long counts or enlarged text crowd the columns.
        val fontScale = LocalDensity.current.fontScale
        if (maxWidth < 300.dp * fontScale || metrics.any { it.first.length > 6 }) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                metrics.forEach { (value, label) ->
                    Row(
                        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = label,
                            modifier = Modifier.weight(1f).padding(end = 12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(text = value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    }
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                metrics.forEachIndexed { index, (value, label) ->
                    val last = index == metrics.lastIndex
                    Column(
                        modifier = (if (last) Modifier else Modifier.weight(1f))
                            .semantics(mergeDescendants = true) {},
                        horizontalAlignment = if (last) Alignment.End else Alignment.Start
                    ) {
                        Text(text = value, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                        Text(
                            text = label,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
