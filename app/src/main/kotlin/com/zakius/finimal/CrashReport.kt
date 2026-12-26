package com.zakius.finimal

import android.content.ClipData
import android.content.ClipboardManager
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

internal object CrashReport {
    var text by mutableStateOf<String?>(null)

    @Composable
    fun Button() {
        val report = text ?: return
        var open by remember { mutableStateOf(false) }
        TextButton(onClick = { open = true }, Modifier.padding(horizontal = 8.dp)) { Text("Last crash or freeze") }
        if (!open) return
        val context = LocalContext.current
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text("Last crash or freeze") },
            text = { Text(report, Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall) },
            confirmButton = {
                TextButton(onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard.setPrimaryClip(ClipData.newPlainText("finimal", report))
                    open = false
                }) { Text("Copy") }
            },
            dismissButton = { TextButton(onClick = { open = false }) { Text("Close") } },
        )
    }
}
