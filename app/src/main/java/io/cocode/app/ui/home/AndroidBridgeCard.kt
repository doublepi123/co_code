package io.cocode.app.ui.home

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.cocode.app.R
import io.cocode.app.accessibility.AndroidBridge
import io.cocode.app.accessibility.BridgeTarget
import io.cocode.app.ui.components.ChamberCard

@Composable
internal fun AndroidBridgeCard(onOpenTools: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val state by AndroidBridge.state.collectAsState()
    var targets by remember { mutableStateOf<List<BridgeTarget>?>(null) }
    var selected by remember { mutableStateOf<BridgeTarget?>(null) }
    ChamberCard(modifier = modifier) {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(R.string.android_bridge_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.android_bridge_disclosure), style = MaterialTheme.typography.bodySmall)
            val active = state.target
            when {
                active != null -> {
                    Text(stringResource(R.string.android_bridge_active, active.label))
                    OutlinedButton(onClick = { AndroidBridge.revoke() }) {
                        Text(stringResource(R.string.android_bridge_stop))
                    }
                }
                !state.connected -> {
                    OutlinedButton(onClick = {
                        runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    }) { Text(stringResource(R.string.android_bridge_permission)) }
                }
                state.runtime -> {
                    OutlinedButton(onClick = { targets = AndroidBridge.candidates(context) }) {
                        Text(stringResource(R.string.android_bridge_choose))
                    }
                }
                else -> Text(stringResource(R.string.android_bridge_runtime_required))
            }
            if (state.runtime) {
                TextButton(onClick = onOpenTools) { Text(stringResource(R.string.android_bridge_open_tools)) }
            }
        }
    }

    targets?.let { candidates ->
        AlertDialog(
            onDismissRequest = { targets = null },
            title = { Text(stringResource(R.string.android_bridge_choose)) },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    if (candidates.isEmpty()) Text(stringResource(R.string.android_bridge_empty))
                    candidates.forEach { target ->
                        TextButton(onClick = { selected = target; targets = null }) {
                            Text("${target.label}\n${target.packageName}")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { targets = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
    selected?.let { target ->
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text(stringResource(R.string.android_bridge_choose)) },
            text = { Text(stringResource(R.string.android_bridge_confirm, target.label, target.packageName)) },
            confirmButton = {
                TextButton(
                    enabled = state.runtime && state.connected,
                    onClick = {
                        AndroidBridge.grant(context, target)
                        selected = null
                    },
                ) { Text(stringResource(R.string.android_bridge_grant)) }
            },
            dismissButton = {
                TextButton(onClick = { selected = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}
