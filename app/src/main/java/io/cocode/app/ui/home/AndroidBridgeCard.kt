package io.cocode.app.ui.home

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.cocode.app.R
import io.cocode.app.accessibility.AndroidBridge
import io.cocode.app.ui.components.ChamberCard

@Composable
internal fun AndroidBridgeCard(onOpenTools: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val state by AndroidBridge.state.collectAsState()
    LaunchedEffect(Unit) { AndroidBridge.load(context) }
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    ChamberCard(modifier = modifier) {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(R.string.android_bridge_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.android_bridge_disclosure), style = MaterialTheme.typography.bodySmall)
            val openAppInfo = {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
                    )
                }
            }
            if (!state.connected) {
                OutlinedButton(
                    onClick = { runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } },
                    modifier = Modifier.padding(top = 8.dp),
                ) { Text(stringResource(R.string.android_bridge_permission)) }
                Text(
                    stringResource(R.string.android_bridge_restricted_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = secondary,
                    modifier = Modifier.padding(top = 8.dp),
                )
                TextButton(onClick = { openAppInfo() }) { Text(stringResource(R.string.android_bridge_app_info)) }
            } else {
                Row(
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .toggleable(
                            value = state.enabled,
                            role = Role.Switch,
                            onValueChange = { AndroidBridge.setEnabled(context, it) },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.android_bridge_enabled),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = state.enabled, onCheckedChange = null)
                }
                Row(
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .toggleable(
                            value = state.overlay,
                            role = Role.Switch,
                            onValueChange = { AndroidBridge.setOverlayEnabled(context, it) },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.android_bridge_overlay),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = state.overlay, onCheckedChange = null)
                }
                Text(
                    stringResource(R.string.android_bridge_overlay_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = secondary,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                Text(
                    stringResource(
                        if (state.runtime) R.string.android_bridge_ready else R.string.android_bridge_runtime_required,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = secondary,
                )
                Text(
                    stringResource(R.string.android_bridge_background_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = secondary,
                    modifier = Modifier.padding(top = 8.dp),
                )
                TextButton(onClick = { openAppInfo() }) { Text(stringResource(R.string.android_bridge_app_info)) }
            }
            if (state.runtime) {
                TextButton(onClick = onOpenTools) { Text(stringResource(R.string.android_bridge_open_tools)) }
            }
        }
    }
}
