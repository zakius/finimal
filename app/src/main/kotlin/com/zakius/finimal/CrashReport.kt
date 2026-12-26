package com.zakius.finimal

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import finimal.core.catching

internal object CrashReport {
    var text by mutableStateOf<String?>(null)

    @Composable
    fun Button() {
        val report = text ?: return
        var open by remember { mutableStateOf(false) }
        TextButton(onClick = { open = true }, Modifier.padding(horizontal = 8.dp)) { Text("Last crash or freeze") }
        if (!open) return
        val context = LocalContext.current
        val scroll = rememberScrollState()
        AlertDialog(
            modifier = Modifier.onPreviewKeyEvent {
                if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val step = scroll.viewportSize * 0.8f
                when (it.key) {
                    Key.DirectionUp -> scroll.dispatchRawDelta(-step) != 0f
                    Key.DirectionDown -> scroll.dispatchRawDelta(step) != 0f
                    else -> false
                }
            },
            onDismissRequest = { open = false },
            title = { Text("Last crash or freeze") },
            text = { Text(report, Modifier.verticalScroll(scroll), style = MaterialTheme.typography.bodySmall) },
            confirmButton = {
                TextButton(onClick = {
                    val copied = catching {
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                        clipboard.setPrimaryClip(ClipData.newPlainText("finimal", report))
                    }.isSuccess
                    if (copied) {
                        if (Build.VERSION.SDK_INT < 33 || App.tv) toast("Copied")
                        open = false
                    } else {
                        toast("Couldn’t copy the report")
                    }
                }) { Text("Copy") }
            },
            dismissButton = { TextButton(onClick = { open = false }) { Text("Close") } },
        )
    }
}
