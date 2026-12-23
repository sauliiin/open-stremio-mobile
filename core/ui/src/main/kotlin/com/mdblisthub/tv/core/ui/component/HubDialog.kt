package com.mdblisthub.tv.core.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * A [Dialog] that speaks the app's language rather than the phone's.
 *
 * A dialog is its own window, and a window's composition publishes a fresh
 * configuration read from the Activity, which discards the one `MainActivity`
 * wrapped for the language picked in Settings. Every dialog on a phone set to
 * another language came out in the phone's.
 *
 * The resources are handed over, not the context: anything inside that opens
 * another app needs the window's own context, not the wrapped one.
 */
@Composable
fun HubDialog(
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    content: @Composable () -> Unit,
) {
    val resources = LocalResources.current
    val configuration = LocalConfiguration.current
    Dialog(onDismissRequest = onDismissRequest, properties = properties) {
        CompositionLocalProvider(
            LocalResources provides resources,
            LocalConfiguration provides configuration,
            content = content,
        )
    }
}
