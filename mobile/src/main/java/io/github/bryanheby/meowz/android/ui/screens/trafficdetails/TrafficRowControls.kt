package io.github.bryanheby.meowz.android.ui.screens.trafficdetails

import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.traffic.TrafficOrder
import io.github.bryanheby.meowz.android.traffic.TrafficSort
import io.github.bryanheby.meowz.android.ui.theme.meowzAndroid
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun TrafficPageControls(state: TrafficDetailsUiState, onChange: (Int) -> Unit) {
    val previous = state.previousOffset
    val next = state.nextOffset
    val count = state.report?.rows?.size ?: 0
    if (count == 0 && previous == null) return
    val multiple = previous != null || next != null
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
        horizontalArrangement = if (multiple) Arrangement.SpaceBetween else Arrangement.Center,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (multiple) {
            TextButton(onClick = { previous?.let(onChange) }, enabled = previous != null) {
                Text(stringResource(R.string.traffic_previous_page))
            }
        }
        if (count > 0) {
            val last = state.offset.toLong() + count
            Text(
                stringResource(R.string.traffic_page_range, state.offset + 1L, last, state.report?.totalRows ?: last),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.meowzAndroid.mutedText,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("traffic_page_range"),
            )
        }
        if (multiple) {
            TextButton(onClick = { next?.let(onChange) }, enabled = next != null) {
                Text(stringResource(R.string.traffic_next_page))
            }
        }
    }
}

private val TrafficOrder.label: Int
    get() = when (sort) {
        TrafficSort.Bytes -> if (ascending) R.string.traffic_sort_bytes_low else R.string.traffic_sort_bytes_high
        TrafficSort.Requests -> if (ascending) R.string.traffic_sort_requests_low else R.string.traffic_sort_requests_high
        TrafficSort.Name -> if (ascending) R.string.traffic_sort_name_az else R.string.traffic_sort_name_za
        TrafficSort.LastSeen -> if (ascending) R.string.traffic_sort_oldest else R.string.traffic_sort_latest
    }

@Composable
internal fun TrafficOrderPicker(order: TrafficOrder, supportsLastSeen: Boolean, onChange: (TrafficOrder) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = stringResource(R.string.traffic_sort_by),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.meowzAndroid.mutedText,
            modifier = Modifier.weight(1f).padding(start = 4.dp),
        )
        Box {
            TextButton(onClick = { expanded = true }, modifier = Modifier.testTag("traffic_sort")) {
                Text(stringResource(order.label))
                Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                for (sort in listOf(TrafficSort.LastSeen, TrafficSort.Bytes, TrafficSort.Requests, TrafficSort.Name)) {
                    val choice = order.select(sort)
                    DropdownMenuItem(
                        text = { Text(stringResource(choice.label)) },
                        enabled = supportsLastSeen || sort != TrafficSort.LastSeen,
                        trailingIcon = {
                            if (sort == order.sort) Icon(Icons.Filled.Check, contentDescription = null)
                        },
                        onClick = {
                            expanded = false
                            onChange(choice)
                        },
                        modifier = Modifier.testTag("traffic_sort_${sort.name}").semantics { selected = sort == order.sort },
                    )
                }
            }
        }
        val reversed = order.copy(ascending = !order.ascending)
        IconButton(onClick = { onChange(reversed) }, modifier = Modifier.testTag("traffic_sort_reverse")) {
            Icon(
                if (order.ascending) Icons.Filled.ArrowUpward else Icons.Filled.ArrowDownward,
                contentDescription = stringResource(reversed.label),
            )
        }
    }
    if (!supportsLastSeen) {
        Text(
            stringResource(R.string.traffic_sort_legacy),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.meowzAndroid.mutedText,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
        )
    }
}

private val shortDate = DateTimeFormatter.ofPattern("MM-dd HH:mm")
private val exactTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS XXX")

/** Use one clock sample per refresh for the whole list. Clock skew never means "just now". */
internal fun trafficAccessTime(
    seen: Long?,
    now: Long,
    unknown: String,
    justNow: String,
    relative: (Long, Long) -> String,
    zone: ZoneId = ZoneId.systemDefault(),
): String = when {
    seen == null || seen <= 0 -> unknown
    seen > now || now - seen >= 86_400_000L -> shortDate.format(Instant.ofEpochMilli(seen).atZone(zone))
    now - seen < 60_000L -> justNow
    else -> relative(seen, now)
}

internal fun trafficExactTime(seen: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    exactTime.format(Instant.ofEpochMilli(seen).atZone(zone))

/** Tapping the timestamp also works in the last grouping, where rows no longer drill down. */
@Composable
internal fun TrafficLastSeen(seen: Long?, now: Long, name: String) {
    val unknown = stringResource(R.string.traffic_details_unknown)
    val justNow = stringResource(R.string.traffic_just_now)
    val label = trafficAccessTime(seen, now, unknown, justNow, relative = { time, reference ->
        DateUtils.getRelativeTimeSpanString(time, reference, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE)
            .toString()
    })
    var opened by remember { mutableStateOf<Long?>(null) }
    val action = if (seen != null && seen > 0) {
        Modifier.clickable(role = Role.Button, onClickLabel = stringResource(R.string.traffic_access_time)) { opened = seen }
    } else {
        Modifier
    }
    val muted = MaterialTheme.meowzAndroid.mutedText
    Row(
        modifier = action.padding(end = 8.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Schedule, contentDescription = null, tint = muted, modifier = Modifier.size(13.dp))
        Spacer(Modifier.size(3.dp))
        Text(label, style = MaterialTheme.typography.bodySmall, color = muted)
    }
    // Keep the exact instant the user tapped, even as the next poll updates the row.
    opened?.let { instant ->
        AlertDialog(
            onDismissRequest = { opened = null },
            title = { Text(stringResource(R.string.traffic_access_time)) },
            text = { Text("$name\n${trafficExactTime(instant)}") },
            confirmButton = {
                TextButton(onClick = { opened = null }) { Text(stringResource(R.string.common_close)) }
            },
        )
    }
}
