package com.localfirst.assistant.ui.genui

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.localfirst.assistant.genui.UiAction
import com.localfirst.assistant.genui.UiFallback
import com.localfirst.assistant.ui.NativeResponseContent

/** What an interface reply needs from the chat: its runtime sessions, images, bindings and a way to send. */
internal class GenUiHost(
    val sessions: GenUiSessions,
    val images: GenUiImages?,
    /** The conversation's id, or "draft"/"incognito" before it is saved. */
    val conversation: String,
    val bindings: Map<String, Any?>,
    /** Sends text as the user's next message; false when FRIDAY is still busy. */
    val sendMessage: (String) -> Boolean,
)

/** An assistant reply written in the interface language, rendered with native components. */
@Composable
internal fun GenUiMessage(index: Int, text: String, streaming: Boolean, host: GenUiHost) {
    val session = remember(host.conversation, index) { host.sessions.session(host.conversation, index, host.bindings) }
    LaunchedEffect(session, text, streaming) { session.update(text, complete = !streaming) }
    val result by session.result.collectAsState()
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val clipboard = LocalClipboardManager.current
    var entity by remember { mutableStateOf<Any?>(null) }
    val act: (UiAction) -> Unit = { action ->
        when (action) {
            is UiAction.NewTurn -> if (!host.sendMessage(action.text)) Toast.makeText(context, "FRIDAY is still answering. Try again in a moment.", Toast.LENGTH_SHORT).show()
            is UiAction.Copy -> { clipboard.setText(AnnotatedString(action.text)); Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show() }
            is UiAction.OpenUrl -> runCatching { uri.openUri(action.url) }
            is UiAction.Share -> runCatching { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, action.text), null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            is UiAction.Toast -> Toast.makeText(context, action.text, Toast.LENGTH_SHORT).show()
            is UiAction.OpenEntity -> entity = action.ref
        }
    }
    val genContext = remember(session, streaming, host) {
        GenUiContext(
            dispatch = { callback, args -> session.dispatch(callback, args) { actions -> actions.forEach(act) } },
            act = act,
            images = host.images,
            bindings = host.bindings,
            animate = streaming,
            appBlocks = session.appBlocks,
            fields = session.fields,
        )
    }
    val nodes = result?.nodes
    var expanded by remember(host.conversation, index) { mutableStateOf(false) }
    val expandable = remember(nodes) {
        nodes != null && nodes.any { hasExpandableNode(it) }
    }
    if (nodes == null) {
        // The first compile takes milliseconds; until then the text reads as Markdown.
        NativeResponseContent(remember(text) { UiFallback.markdown(text, complete = !streaming) })
    } else {
        GenUiContent(nodes, genContext)
        if (!streaming && expandable) {
            Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Expand full screen",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { expanded = true }.padding(vertical = 2.dp),
                )
            }
        }
        // ChatGPT drops failing parts silently; FRIDAY says so, with the reasons a tap away.
        val problems = result?.diagnostics.orEmpty().filter { it.code in VISIBLE_PROBLEMS }
        if (!streaming && problems.isNotEmpty()) {
            var open by remember { mutableStateOf(false) }
            Column(Modifier.padding(top = 4.dp)) {
                Text(
                    "Part of this answer couldn't be shown · ${if (open) "Hide" else "Details"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clickable { open = !open },
                )
                if (open) problems.take(8).forEach { Text("• ${it.message}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
        if (expanded) {
            Dialog(onDismissRequest = { expanded = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column(Modifier.fillMaxSize().padding(16.dp)) {
                        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Interactive view", style = MaterialTheme.typography.titleMedium)
                            TextButton(onClick = { expanded = false }) { Text("Done") }
                        }
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                            GenUiContent(nodes, genContext)
                        }
                    }
                }
            }
        }
    }
    entity?.let { EntityDetails(it, act) { entity = null } }
}

private fun hasExpandableNode(node: com.localfirst.assistant.genui.UiNode): Boolean = when (node) {
    is com.localfirst.assistant.genui.UiElement -> node.type in EXPANDABLE_TYPES || node.children.any(::hasExpandableNode)
    else -> false
}

private val EXPANDABLE_TYPES = setOf("compare", "kanban", "chart", "table", "diff", "quiz", "flashcard", "grid")
private val VISIBLE_PROBLEMS = setOf("runtime_error", "watchdog", "unknown_component", "parse_failed", "object_as_child", "render_loop")
