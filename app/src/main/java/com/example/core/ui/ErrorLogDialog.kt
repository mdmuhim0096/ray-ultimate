package com.example.core.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

@Composable
fun ErrorLogDialog(
    title: String,
    logText: String?,
    onDismiss: () -> Unit,
    onClear: (() -> Unit)? = null,
    copyButtonTag: String = "copy_error_log_button",
    clearButtonTag: String = "clear_error_log_button",
    closeButtonTag: String = "close_error_log_button"
) {
    val context = LocalContext.current
    val hasLog = !logText.isNullOrBlank()
    val displayText = if (hasLog) logText else "No errors recorded yet."

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 72.dp, max = 320.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp)
                    ) {
                        SelectionContainer {
                            Text(
                                text = displayText,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace
                                ),
                                color = if (hasLog) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (hasLog && onClear != null) {
                    TextButton(
                        onClick = onClear,
                        modifier = Modifier.testTag(clearButtonTag)
                    ) {
                        Text("Clear", maxLines = 1, softWrap = false)
                    }
                }
                if (hasLog) {
                    Button(
                        onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            clipboard?.setPrimaryClip(
                                ClipData.newPlainText("Ray Error Log", logText)
                            )
                            Toast.makeText(context, "Error log copied", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.testTag(copyButtonTag)
                    ) {
                        Text("Copy Log", maxLines = 1, softWrap = false)
                    }
                } else {
                    Button(
                        onClick = onDismiss,
                        modifier = Modifier.testTag(closeButtonTag)
                    ) {
                        Text("Close", maxLines = 1, softWrap = false)
                    }
                }
            }
        },
        dismissButton = {
            if (hasLog) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag(closeButtonTag)
                ) {
                    Text("Close", maxLines = 1, softWrap = false)
                }
            }
        }
    )
}
