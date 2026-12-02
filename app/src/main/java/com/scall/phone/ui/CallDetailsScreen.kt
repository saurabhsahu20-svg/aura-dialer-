package com.scall.phone.ui

import android.provider.CallLog
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.content.Context
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Message
import androidx.compose.material.icons.filled.CallReceived
import androidx.compose.material.icons.filled.CallMade
import androidx.compose.material.icons.filled.CallMissed
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.scall.phone.data.RecentEntry
import com.scall.phone.data.PhoneRepository
import com.scall.phone.data.contactLookupKey
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Call-log DATE is the event's recorded timestamp; it is not guaranteed to
 * be the exact second the remote party picked up a ringing cellular call.
 */
internal fun formatCallLogDateTime(
    timestamp: Long,
    locale: Locale = Locale.getDefault(),
    zone: TimeZone = TimeZone.getDefault()
): String = SimpleDateFormat("EEE, dd MMM yyyy • hh:mm:ss a", locale).apply {
    timeZone = zone
}.format(Date(timestamp))

/**
 * Estimated end = recorded event timestamp + provider duration.
 * Android CallLog duration is seconds; the provider does not supply the
 * exact separate connected-at / ended-at timestamps for regular calls.
 */
internal fun estimatedCallEndMillis(timestamp: Long, seconds: Long): Long? {
    if (timestamp < 0L || seconds <= 0L || seconds > Long.MAX_VALUE / 1000L) return null
    val delta = seconds * 1000L
    if (timestamp > Long.MAX_VALUE - delta) return null
    return timestamp + delta
}

internal fun callEventTimeLabel(type: Int): String = when (type) {
    CallLog.Calls.INCOMING_TYPE -> "Incoming call recorded at"
    CallLog.Calls.OUTGOING_TYPE -> "Outgoing call recorded at"
    CallLog.Calls.MISSED_TYPE -> "Missed call recorded at"
    else -> "Call recorded at"
}

internal fun preciseCallTypeLabel(type: Int): String = when (type) {
    CallLog.Calls.INCOMING_TYPE -> "Incoming call"
    CallLog.Calls.OUTGOING_TYPE -> "Outgoing call"
    CallLog.Calls.MISSED_TYPE -> "Missed call"
    CallLog.Calls.REJECTED_TYPE -> "Rejected call"
    CallLog.Calls.BLOCKED_TYPE -> "Blocked call"
    CallLog.Calls.VOICEMAIL_TYPE -> "Voicemail"
    CallLog.Calls.ANSWERED_EXTERNALLY_TYPE -> "Answered on another device"
    else -> "Other call"
}

/**
 * Group by the whole normalized phone number, not just the last few digits.
 * Unknown/private calls have no dependable identity and must never be
 * combined as if they came from the same person.
 */
internal fun callsForSameNumber(calls: List<RecentEntry>, selected: RecentEntry): List<RecentEntry> {
    val key = contactLookupKey(selected.number) ?: return listOf(selected)
    return calls.asSequence()
        .filter { contactLookupKey(it.number) == key }
        .sortedWith(compareByDescending<RecentEntry> { it.timestamp }.thenByDescending { it.id })
        .toList()
}

@Composable
internal fun CallDetailsScreen(
    selected: RecentEntry,
    relatedCalls: List<RecentEntry>,
    note: String,
    title: String?,
    photo: String?,
    onSelectCall: (RecentEntry) -> Unit,
    onCall: (String) -> Unit,
    onMessage: (String) -> Unit
) {

    val locale = Locale.getDefault()
    val context = LocalContext.current
    val phoneAccounts = remember(context) {
        PhoneRepository(context.applicationContext).availableSimAccounts()
    }
    val accountLabels = remember(phoneAccounts) {
        val telephony = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        phoneAccounts.associate { account ->
            // A call-capable account's list position is NOT necessarily the SIM slot.
            val trueSlot = if (Build.VERSION.SDK_INT >= 30 && telephony != null &&
                context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) ==
                    PackageManager.PERMISSION_GRANTED) {
                runCatching {
                    val subscriptionId = telephony.getSubscriptionId(account.handle)
                    if (subscriptionId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                        SubscriptionManager.getSlotIndex(subscriptionId)
                    } else -1
                }.getOrDefault(-1)
            } else -1
            account.handle.id to if (trueSlot >= 0) "SIM ${trueSlot + 1}"
                else account.label
        }
    }
    val history = remember(relatedCalls, selected.id) {
        relatedCalls.sortedWith(compareByDescending<RecentEntry> { it.timestamp }
            .thenByDescending { it.id })
    }
    var simFilter by remember { mutableStateOf<String?>(null) }
    val knownAccounts = remember(history, accountLabels) {
        history.mapNotNull { it.phoneAccountId }
            .distinct().filter { it in accountLabels }.sortedBy { accountLabels[it] }
    }
    val visible = remember(history, simFilter) {
        if (simFilter == null) history
        else history.filter { it.phoneAccountId == simFilter }
    }
    val grouped = remember(visible) {
        visible.groupBy {
            SimpleDateFormat("yyyyMMdd", locale).format(Date(it.timestamp))
        }
    }
    val ink = Color(0xFFEFF1F6)
    val sub = Color(0xFFA6AAB5)
    val panel = Color(0xFF101114)

    LazyColumn(
        modifier = Modifier.fillMaxSize().background(Color(0xFF08090B)),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 30.dp),
        verticalArrangement = Arrangement.spacedBy(13.dp)
    ) {
        item {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ContactAvatar(title?.ifBlank { selected.name } ?: selected.name, photo, size = 52.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(title?.ifBlank { selected.name } ?: selected.name,
                        color = ink, style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold, maxLines = 1)
                    Text("Call history", color = sub, style = MaterialTheme.typography.bodyMedium)
                }
                IconButton(onClick = { onCall(selected.number) }, enabled = selected.number.isNotBlank()) {
                    Icon(Icons.Default.Call, "Call contact", tint = Color(0xFF66AAFF))
                }
                IconButton(onClick = { onMessage(selected.number) }, enabled = selected.number.isNotBlank()) {
                    Icon(Icons.Default.Message, "Message contact", tint = ink)
                }
            }
        }
        if (knownAccounts.isNotEmpty()) {
            item {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = simFilter == null, onClick = { simFilter = null },
                        label = { Text("All") }
                    )
                    knownAccounts.forEach { account ->
                        FilterChip(
                            selected = simFilter == account,
                            onClick = { simFilter = account },
                            label = { Text(accountLabels[account] ?: "SIM") }
                        )
                    }
                }
            }
        }
        if (visible.isEmpty()) {
            item { Text("No calls for this SIM", color = sub, modifier = Modifier.padding(20.dp)) }
        }
        grouped.forEach { (_, calls) ->
            val first = calls.first()
            item(key = "day-${SimpleDateFormat("yyyyMMdd", locale).format(Date(first.timestamp))}") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(17.dp),
                    color = panel,
                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF393A40))
                ) {
                    Column(Modifier.padding(horizontal = 17.dp, vertical = 14.dp)) {
                        Text(callHistoryDayTitle(first.timestamp, locale),
                            color = sub, style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(12.dp))
                        calls.forEachIndexed { index, entry ->
                            Row(
                                Modifier.fillMaxWidth()
                                    .clickable { onSelectCall(entry) }
                                    .padding(vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val missed = entry.type == CallLog.Calls.MISSED_TYPE
                                Icon(
                                    when (entry.type) {
                                        CallLog.Calls.INCOMING_TYPE -> Icons.Default.CallReceived
                                        CallLog.Calls.OUTGOING_TYPE -> Icons.Default.CallMade
                                        else -> Icons.Default.CallMissed
                                    },
                                    contentDescription = preciseCallTypeLabel(entry.type),
                                    tint = if (missed) Color(0xFFFF565F) else sub,
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(Modifier.width(17.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(SimpleDateFormat("HH:mm", locale).format(Date(entry.timestamp)),
                                        color = ink, style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold)
                                    Text(
                                        "${entry.phoneAccountId?.let(accountLabels::get) ?: "•"} · " +
                                            preciseCallTypeLabel(entry.type).removeSuffix(" call") +
                                            " · " + entry.number,
                                        color = sub, style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1
                                    )
                                }
                                if (entry.duration > 0L && !missed) {
                                    Text(formatCallDuration(entry.duration),
                                        color = sub, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            if (index < calls.lastIndex) {
                                HorizontalDivider(color = Color(0xFF313238),
                                    modifier = Modifier.padding(start = 39.dp))
                            }
                        }
                    }
                }
            }
        }
        item {
            Text("Tap a call to view its exact recorded details below. " +
                "Call times and durations come from Android call history.",
                color = sub, style = MaterialTheme.typography.bodySmall)
        }
        item {
            val approximateEnd = estimatedCallEndMillis(selected.timestamp, selected.duration)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = panel
            ) {
                Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(11.dp)) {
                    Text("Selected call details", color = ink,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold)
                    CallDetailsField(callEventTimeLabel(selected.type),
                        formatCallLogDateTime(selected.timestamp, locale))
                    CallDetailsField("Call duration",
                        if (selected.duration > 0L) formatCallDuration(selected.duration)
                        else "Not recorded")
                    approximateEnd?.let {
                        CallDetailsField("Approximate end time",
                            formatCallLogDateTime(it, locale))
                    }
                    if (note.isNotBlank()) CallDetailsField("Note", note)
                }
            }
        }
    }
}

@Composable
private fun CallDetailsField(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium,
            color = Color(0xFFA6AAB5))
        Text(value, style = MaterialTheme.typography.bodyLarge,
            color = Color(0xFFEFF1F6), fontWeight = FontWeight.SemiBold)
    }
}

/** Use the calendar day, not a rolling 24-hour window, for Today/Yesterday. */
internal fun callHistoryDayTitle(timestamp: Long, locale: Locale = Locale.getDefault()): String {
    val day = Calendar.getInstance().apply {
        timeInMillis = timestamp
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
    val today = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
    if (day.timeInMillis == today.timeInMillis) return "Today"
    today.add(Calendar.DATE, -1)
    if (day.timeInMillis == today.timeInMillis) return "Yesterday"
    return SimpleDateFormat("EEEE, dd MMM", locale).format(Date(timestamp))
}
