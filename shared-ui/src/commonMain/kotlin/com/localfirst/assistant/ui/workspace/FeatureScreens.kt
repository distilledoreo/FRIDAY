@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.localfirst.assistant.ui.workspace

import com.localfirst.assistant.ui.safeOpen

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.localfirst.assistant.client.*
import com.localfirst.assistant.ui.*
import com.localfirst.assistant.ui.wire.JSONObject
import com.localfirst.assistant.ui.wire.JSONArray
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*

val LocalOAuthLauncher = staticCompositionLocalOf<((String) -> Unit)?> { null }
/** A workspace image by path, decoded to fit `maxEdge` pixels on its longest side (a gallery tile needs far fewer
 *  than the original's), or null when unavailable. */
val LocalFeatureImages = staticCompositionLocalOf<suspend (path: String, maxEdge: Int) -> ImageBitmap?> { { _, _ -> null } }

@Composable
private fun ServiceScreen(title: String, vm: FeatureController, initialTask: String? = null, initialSession: String? = null, content: LazyListScope.(FeatureState) -> Unit) {
    val state by vm.state.collectAsState()
    LaunchedEffect(title, initialTask, initialSession) { vm.open(when(title) { "Library" -> "files"; "Images" -> "images"; "Videos" -> "videos"; "Accounts" -> "accounts"; else -> "activity" }, initialTask, initialSession) }
    FridayVisibleEffect(title) { if (title != "Library") while (true) { delay(vm.refreshDelayMillis()); vm.refresh() } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item(key = "service-header") { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) { Text(title, Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium); TextButton({ vm.refresh() }, enabled = !state.busy && !state.fileLoading) { Text("Refresh") } }
            // Loading must not recreate a focused input or move it to a different lazy-list slot.
            Box(Modifier.fillMaxWidth().height(4.dp)) { if (state.busy || state.fileLoading) LinearProgressIndicator(Modifier.fillMaxWidth()) }
        } }
        state.error?.let { item(key = "service-error") { Text(it, color = MaterialTheme.colorScheme.error) } }
        content(state)
    }
}

@Composable
fun LibraryScreen(vm: FeatureController, open: (String) -> Unit, attach: (() -> Unit)? = null, reuse: ((String) -> Unit)? = null) {
    // Library shows the persistent collection in ordinary chats; hosts leave incognito before opening it,
    // so reuse always references a saved file into an ordinary draft and never crosses the private boundary.
    var deleting by remember { mutableStateOf<JsonObject?>(null) }
    var artifacts by remember { mutableStateOf(false) }
    var viewing by remember { mutableStateOf<String?>(null) }
    val artifactState by vm.artifacts.state.collectAsState()
    if (artifacts) com.localfirst.assistant.ui.artifacts.ArtifactWorkspace(vm.artifacts, open) { artifacts = false }
    viewing?.let { id -> androidx.compose.ui.window.Dialog(onDismissRequest = { viewing = null }, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) { Column(Modifier.fillMaxSize().padding(20.dp).verticalScroll(rememberScrollState())) {
            TextButton({ viewing = null }) { Text("Close preview") }
            artifactState.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (artifactState.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            artifactState.preview?.takeIf { it.string("source") == id }?.let { com.localfirst.assistant.ui.artifacts.ArtifactPreview(vm.artifacts, it) }
            TextButton({ open(id) }) { Text("Download original") }
        } }
    } }
    ServiceScreen("Library", vm) { state ->
        item(key = "artifact-entry") { Button({ artifacts = true }) { Text("Documents, apps, slides and sheets") } }
        item(key = "library-controls") { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(state.fileQuery, vm::searchFiles, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("Search filenames") }, trailingIcon = { if (state.fileQuery.isNotEmpty()) TextButton({ vm.searchFiles("") }) { Text("Clear") } })
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("all" to "All files", "images" to "Images", "documents" to "Documents", "audio" to "Audio", "video" to "Video", "other" to "Other").forEach { (kind, label) ->
                    FilterChip(state.fileKind == kind, { vm.filterFiles(kind) }, label = { Text(label) })
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("recent" to "Newest first", "name" to "Name A–Z", "size" to "Largest first").forEach { (sort, label) ->
                    FilterChip(state.fileSort == sort, { vm.sortFiles(sort) }, label = { Text(label) })
                }
            }
            if (!state.fileLoading && state.error == null) Text("${state.files.size} of ${state.fileTotal} files", style = MaterialTheme.typography.bodySmall)
        } }
        if (attach != null) item { Button(attach, enabled = !state.busy) { Text("Upload files") } }
        if (state.files.isEmpty() && !state.busy && !state.fileLoading && state.error == null) item {
            Text(if (state.fileQuery.isNotBlank() || state.fileKind != "all") "No files match this search and file type." else "Uploaded files and files created by FRIDAY appear here.")
        }
        items(state.files, key = { it.string("id") }) { file -> FridayCard(Modifier.fillMaxWidth()) {
            ListItem(headlineContent = { Text(file.string("name")) }, supportingContent = { Text("${file.string("size")} bytes · ${file.string("mime")}") },
                modifier = Modifier.clickable { open(file.string("id")) }, trailingContent = { MoreActions(buildList {
                    val suffix = file.string("name").substringAfterLast('.').lowercase()
                    if (suffix in listOf("pdf", "docx", "pptx", "png", "jpg", "jpeg", "webp")) add("Preview" to { viewing = file.string("id"); vm.artifacts.preview(file.string("id")) })
                    if (suffix in listOf("docx", "md", "txt", "xlsx", "csv", "tsv", "pptx")) add("Import as editable artifact" to { artifacts = true; vm.artifacts.import(file.string("id")) })
                    if (suffix == "zip") add("Restore artifact backup as copies" to { artifacts = true; vm.artifacts.restoreBackup(file.string("id")) })
                    if (reuse != null) add("Add to chat" to { reuse(file.string("id")) })
                    add("Delete" to { deleting = file })
                }) })
        } }
        if (state.fileNextOffset != null) item { TextButton({ vm.moreFiles() }, enabled = !state.fileLoading) { Text("Load more files") } }
    }
    deleting?.let { file -> AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Delete ${file.string("name") }?") }, text = { Text("Chats or tasks using this file may no longer open it.") },
        confirmButton = { TextButton({ vm.change("/workspace/files/${file.string("id")}", "DELETE"); deleting = null }, enabled = !vm.state.value.busy) { Text("Delete") } }, dismissButton = { TextButton({ deleting = null }) { Text("Cancel") } }) }
}

@Composable
fun ServiceImage(path: String, label: String, modifier: Modifier = Modifier) {
    val loader = LocalFeatureImages.current
    val bitmap by produceState<ImageBitmap?>(null, path, loader) { value = runCatching { loader(path, 1280) }.getOrNull() }
    bitmap?.let { Image(it, label, modifier.heightIn(max = 480.dp), contentScale = ContentScale.Fit) } ?: Text("Preview loading or unavailable", style = MaterialTheme.typography.bodySmall)
}

@Composable
fun ImagesScreen(vm: FeatureController, open: (String) -> Unit) {
    var prompt by remember { mutableStateOf("") }
    var aspect by remember { mutableStateOf(0) }; var longest by remember { mutableStateOf(DEFAULT_LONGEST) }
    var seed by remember { mutableStateOf("") }; var transparent by remember { mutableStateOf(false) }
    var references by remember { mutableStateOf(listOf<String>()) }
    var picking by remember { mutableStateOf(false) }; var viewing by remember { mutableStateOf<String?>(null) }
    val state by vm.state.collectAsState()
    fun generate() {
        val (width, height) = imageSize(IMAGE_ASPECTS[aspect], longest)
        vm.change("/workspace/images", body = buildJsonObject {
            put("prompt", prompt.trim()); put("width", width); put("height", height)
            // The PC's image setup decides the step count (its distilled schedule); 8 is the request's nominal value.
            put("steps", 8)
            put("seed", seed.toIntOrNull() ?: kotlin.random.Random.nextInt(Int.MAX_VALUE)); put("transparent", transparent)
            put("reference_file_ids", JsonArray(references.map(::JsonPrimitive)))
        })
        prompt = ""; references = emptyList()
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Newest first, in rows of squares sized to the window: two on a phone, up to six on a wide screen.
        val columns = ((maxWidth - 40.dp) / 168.dp).toInt().coerceIn(2, 6)
        ServiceScreen("Images", vm) { state ->
            item(key = "images-composer") {
                ImageComposer(prompt, { prompt = it }, aspect, { aspect = it }, longest, { longest = it }, seed, { seed = it },
                    transparent, { transparent = it }, references, { id -> references = references - id }, { picking = true },
                    state.busy, ::generate)
            }
            if (state.images.isEmpty()) item(key = "images-empty") {
                Column(Modifier.fillMaxWidth().padding(vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("No images yet", style = MaterialTheme.typography.titleMedium)
                    Text("Describe one above, or ask FRIDAY for one in any chat.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            items(state.images.chunked(columns), key = { row -> "images-" + row.first().string("id") }) { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { job -> ImageTile(job, Modifier.weight(1f)) { viewing = job.string("id") } }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        viewing?.let { id ->
            val job = state.images.firstOrNull { it.string("id") == id }
            if (job == null) viewing = null
            else ImageViewer(job, state.busy, onClose = { viewing = null }, onSave = open,
                onEdit = { artifact -> references = listOf(artifact); prompt = ""; viewing = null },
                onReuse = {
                    prompt = job.string("prompt")
                    (job["request"] as? JsonObject)?.let { r ->
                        val w = r["width"]?.jsonPrimitive?.intOrNull; val h = r["height"]?.jsonPrimitive?.intOrNull
                        if (w != null && h != null && w > 0 && h > 0) {
                            // The closest shape and longest side to the original, which may predate these choices.
                            aspect = IMAGE_ASPECTS.indices.minBy { i -> kotlin.math.abs(IMAGE_ASPECTS[i].first.toDouble() / IMAGE_ASPECTS[i].second - w.toDouble() / h) }
                            longest = IMAGE_LONGEST.minBy { kotlin.math.abs(it - maxOf(w, h)) }
                        }
                    }
                    viewing = null
                },
                onCancel = { vm.change("/workspace/images/$id/cancel") },
                onDelete = { vm.change("/workspace/images/$id", "DELETE"); viewing = null })
        }
    }
    if (picking) ReferencePicker(state.files, references, onDone = { references = it; picking = false }, onDismiss = { picking = false })
}

@Composable
fun VideosScreen(vm: FeatureController, open: (String) -> Unit) {
    var prompt by remember { mutableStateOf("") }
    var seconds by remember { mutableStateOf(4) }; var aspect by remember { mutableStateOf("16:9") }; var quality by remember { mutableStateOf(0) }
    var seed by remember { mutableStateOf("") }
    var inputs by remember { mutableStateOf(listOf<VideoInputDraft>()) }
    var picking by remember { mutableStateOf<String?>(null) }; var viewing by remember { mutableStateOf<String?>(null) }
    val state by vm.state.collectAsState()
    val options = state.videoOptions
    fun generate() {
        vm.change("/workspace/videos", body = buildJsonObject {
            put("prompt", prompt.trim()); put("duration_seconds", seconds); put("aspect", aspect); put("quality", quality)
            put("seed", seed.toIntOrNull() ?: kotlin.random.Random.nextInt(Int.MAX_VALUE))
            put("inputs", JsonArray(inputs.map { input -> buildJsonObject {
                put("kind", input.kind); put("file_id", input.fileId)
                // Times are kept inside the chosen length, which may have shortened since the keyframe was placed.
                input.atSeconds?.let { put("at_seconds", it.coerceIn(0.1f, seconds - 0.1f).toDouble()) }
            } }))
        })
        prompt = ""; inputs = emptyList()
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val columns = ((maxWidth - 40.dp) / 168.dp).toInt().coerceIn(2, 6)
        ServiceScreen("Videos", vm) { state ->
            val available = options?.flag("available") == true
            if (options != null && !available) item(key = "videos-unavailable") {
                Column(Modifier.fillMaxWidth().padding(vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Video isn't set up on this computer", style = MaterialTheme.typography.titleMedium)
                    Text(options.string("detail").ifBlank { "It needs the LTX video runtime and a video config on the PC." },
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (available) {
                item(key = "videos-composer") {
                    VideoComposer(options!!, prompt, { prompt = it }, seconds, { seconds = it }, aspect, { aspect = it },
                        quality, { quality = it }, seed, { seed = it }, inputs, { picking = it },
                        { index -> inputs = inputs.filterIndexed { i, _ -> i != index } },
                        { index, at -> inputs = inputs.mapIndexed { i, input -> if (i == index) input.copy(atSeconds = at) else input } },
                        state.busy, ::generate)
                }
                if (state.videos.isEmpty()) item(key = "videos-empty") {
                    Column(Modifier.fillMaxWidth().padding(vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("No videos yet", style = MaterialTheme.typography.titleMedium)
                        Text("Describe one above, or ask FRIDAY for one in any chat.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                items(state.videos.chunked(columns), key = { row -> "videos-" + row.first().string("id") }) { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { job -> VideoTile(job, Modifier.weight(1f)) { viewing = job.string("id") } }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
        viewing?.let { id ->
            val job = state.videos.firstOrNull { it.string("id") == id }
            if (job == null) viewing = null
            else VideoViewer(job, state.busy, onClose = { viewing = null }, onSave = open,
                onReuse = {
                    prompt = job.string("prompt")
                    (job["request"] as? JsonObject)?.let { r ->
                        r["duration_seconds"]?.jsonPrimitive?.intOrNull?.let { seconds = it }
                        r["aspect"]?.jsonPrimitive?.contentOrNull?.let { aspect = it }
                        r["quality"]?.jsonPrimitive?.intOrNull?.let { quality = it }
                    }
                    viewing = null
                },
                onCancel = { vm.change("/workspace/videos/$id/cancel") },
                onDelete = { vm.change("/workspace/videos/$id", "DELETE"); viewing = null },
                // Continue this video: its frames open the next one.
                onExtend = if ("source_video" in (options?.videoInputs() ?: emptyList())) { artifact ->
                    inputs = inputs.filter { it.kind != "source_video" && it.kind != "start_image" } +
                        VideoInputDraft("source_video", artifact, job.string("prompt").take(60))
                    prompt = ""; viewing = null
                } else null)
        }
    }
    picking?.let { kind ->
        VideoInputPicker(state.files, kind, onPick = { file ->
            inputs = inputs + VideoInputDraft(kind, file.string("id"), file.string("name"), if (kind == "keyframe") seconds / 2f else null)
            picking = null
        }, onDismiss = { picking = null })
    }
}

@Composable
fun ActivityScreen(vm: FeatureController, initialTask: String? = null, initialSession: String? = null, discuss: (String) -> Unit = {}) {
    var prompt by remember { mutableStateOf("") }; var plan by remember { mutableStateOf("Read public sources\nPrepare a cited report") }
    var approval by remember { mutableStateOf<JsonObject?>(null) }; var outgoing by remember { mutableStateOf<JsonObject?>(null) }
    var followup by remember { mutableStateOf("") }; var runAt by remember { mutableStateOf("") }; var interval by remember { mutableStateOf("0") }; var count by remember { mutableStateOf("1") }
    var mailScopes by remember { mutableStateOf(setOf<String>()) }; var calendarScopes by remember { mutableStateOf(setOf<String>()) }
    var previewPc by remember { mutableStateOf(false) }
    val scheduleTime = runCatching {
        if (runAt.isBlank()) null else {
            val parts = runAt.trim().split(' '); require(parts.size == 2)
            require(com.localfirst.assistant.ui.genui.isoDateMillis(parts[0]) != null)
            val time = parts[1].split(':'); require(time.size == 2 && time[0].toInt() in 0..23 && time[1].toInt() in 0..59)
            resolveTaskStart(parts[0], time[0].toInt(), time[1].toInt(), com.localfirst.assistant.platform.PlatformSystem.currentTimeMillis()) / 1000.0
        }
    }.getOrNull()
    var after by remember { mutableStateOf(0L) }
    ServiceScreen("FRIDAY", vm, initialTask, initialSession) { state ->
        if (state.session != null) {
            val session = state.session!!; val id = session.string("id")
            item { TextButton({ vm.session(null) }) { Text("All activity") }; Text(session.string("title")); Text(session.string("state")); }
            items(session["items"]?.rows().orEmpty(), key = { it.string("id") }) { item -> Column { NativeResponseContent(item.string("text")); item.string("output").takeIf { it.isNotBlank() }?.let { SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall) } } } }
            items(session["permissions"]?.rows().orEmpty()) { permission -> PcPermissionCard(JSONObject(permission.toString()), !state.busy) { pid, reply, remember -> vm.change("/workspace/pc/permissions/$pid", body = buildJsonObject { put("reply", reply); put("remember", remember) }) } }
            items(session["questions"]?.rows().orEmpty()) { question -> PcQuestionCard(JSONObject(question.toString()), !state.busy) { qid, answers -> vm.change("/workspace/pc/questions/$qid" + if (answers == null) "/reject" else "", body = answers?.let { buildJsonObject { put("answers", it.json()) } }) } }
            item { OutlinedTextField(followup, { followup = it.take(20000) }, Modifier.fillMaxWidth(), label = { Text("Follow-up") }); Row {
                Button({ vm.change("/workspace/pc/sessions/$id/messages", body = buildJsonObject { put("prompt", followup) }); followup = "" }, enabled = !state.busy && followup.isNotBlank() && session.string("state") != "busy") { Text("Send") }
                TextButton({ vm.change("/workspace/pc/sessions/$id/abort") }, enabled = !state.busy) { Text("Stop") }
            } }
        } else if (state.task != null) {
            val task = state.task!!; val proposal = task["proposal"] as? JsonObject ?: JsonObject(emptyMap()); val id = task.string("id")
            item { TextButton({ after = 0; vm.task(null) }) { Text("All activity") }; Text(proposal.string("prompt"), style = MaterialTheme.typography.titleLarge); Text(task.string("status")); Text(describePlan(proposal)); Row {
                if (task.string("status") == "proposed") Button({ approval = task }, enabled = !state.busy && state.health.flag("ready")) { Text("Review and start") }
                if (task.string("status") in setOf("proposed", "approved", "running", "scheduled", "awaiting_setup")) TextButton({ vm.change("/workspace/agent/tasks/$id/cancel") }, enabled = !state.busy) { Text("Cancel task and schedule") }
            } }
            (task["result"] as? JsonObject)?.string("text")?.takeIf { it.isNotBlank() }?.let { report -> item { NativeResponseContent(report); TextButton({ discuss(report) }) { Text("Discuss in chat") } } }
            items(task["runs"]?.rows().orEmpty()) { run -> TextButton({ vm.task(run.string("id")) }) { Text("Run ${run.string("created")} · ${run.string("status")}") } }
            items(task["actions"]?.rows().orEmpty()) { action -> TextButton({ outgoing = action }, enabled = action.string("status") == "proposed" && !state.busy) { Text("${(action["payload"] as? JsonObject)?.string("kind")} · ${action.string("status")} · Review exact action") } }
            items(state.events, key = { it.string("seq") }) { event -> Column {
                Text(event.string("kind").replace('_', ' '), style = MaterialTheme.typography.labelLarge); SelectionContainer { Text(event["data"].toString(), style = MaterialTheme.typography.bodySmall) }
                if (event.string("kind") == "screenshot") (event["data"] as? JsonObject)?.let { ServiceImage("/workspace/agent/tasks/$id/screenshots/${it.string("id")}", "Page preview", Modifier.fillMaxWidth()) }
            } }
            item { Row { if (after > 0) TextButton({ after = 0; vm.refresh() }) { Text("First activity") }; if (state.events.size == 200) TextButton({ after = state.events.last().string("seq").toLong(); vm.refresh(after) }) { Text("More activity") } } }
        } else {
            item { Text("Your computer", style = MaterialTheme.typography.titleLarge);
            if (state.pc.flag("computer_use")) { TextButton({ previewPc = !previewPc }) { Text(if (previewPc) "Hide screen" else "View PC screen") }; if (previewPc) ServiceImage("/workspace/pc/screenshot", "PC screen", Modifier.fillMaxWidth()) }; Text(state.pc.string("detail").ifBlank { if (state.pc.flag("ready")) "Ready" else "Unavailable · check computer access settings" }); OutlinedTextField(prompt, { prompt = it.take(8000) }, Modifier.fillMaxWidth(), label = { Text("Give FRIDAY a task") }); Button({ vm.startPc(prompt); prompt = "" }, enabled = prompt.isNotBlank() && !state.busy && state.pc.flag("enabled")) { Text("Start on your computer") } }
            items(state.sessions, key = { "pc-" + it.string("id") }) { session -> TextButton({ vm.session(session.string("id")) }) { Text("${session.string("title")} · ${session.string("state")}") } }
            item { Text("Isolated research", style = MaterialTheme.typography.titleLarge); Text(state.health.string("detail")); Text("Only account reads selected below go to the cloud model. Public web tools are disabled for account-data tasks.", style = MaterialTheme.typography.bodySmall)
            state.accounts.forEach { account ->
                Text(account.string("label"))
                Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(account.string("id") in mailScopes, { checked -> mailScopes = if (checked) mailScopes + account.string("id") else mailScopes - account.string("id") }); Text("Share up to 10 inbox headers") }
                if (account.string("provider") != "imap") Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(account.string("id") in calendarScopes, { checked -> calendarScopes = if (checked) calendarScopes + account.string("id") else calendarScopes - account.string("id") }); Text("Share up to 30 events in next 7 days") }
            }
            OutlinedTextField(plan, { plan = it.take(12000) }, Modifier.fillMaxWidth(), label = { Text("Plan · one step per line") }); OutlinedTextField(runAt, { runAt = it }, Modifier.fillMaxWidth(), label = { Text("Start: YYYY-MM-DD HH:mm (optional)") }); Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) { listOf("Once" to "0", "Hourly" to "3600", "Daily" to "86400", "Weekly" to "604800").forEach { (label, value) -> FilterChip(interval == value, { interval = value }, label = { Text(label) }) } }; OutlinedTextField(count, { count = it }, Modifier.weight(1f), label = { Text("Run count") })
            }; Button({ vm.change("/workspace/agent/tasks", body = buildJsonObject { put("prompt", prompt); put("plan", JsonArray(plan.lines().map(String::trim).filter(String::isNotBlank).map(::JsonPrimitive)));
                    put("data_scopes", buildJsonArray {
                        val now = com.localfirst.assistant.platform.PlatformSystem.currentTimeMillis().toDouble()
                        mailScopes.forEach { id -> add(buildJsonObject { put("account_id", id); put("kind", "inbox"); put("limit", 10) }) }
                        calendarScopes.forEach { id -> add(buildJsonObject { put("account_id", id); put("kind", "calendar"); put("limit", 30); put("start", com.localfirst.assistant.platform.PlatformTime.isoString(now)); put("end", com.localfirst.assistant.platform.PlatformTime.isoString(now + 7 * 86400000.0)) }) }
                    }); if (runAt.isNotBlank()) put("schedule", buildJsonObject { put("run_at", scheduleTime!!); put("interval_seconds", interval.toInt()); put("max_runs", count.toInt()) }) }) }, enabled = !state.busy && prompt.isNotBlank() && plan.isNotBlank() && mailScopes.size + calendarScopes.size <= 5 && (runAt.isBlank() || scheduleTime != null && interval.toIntOrNull() != null && count.toIntOrNull() != null)) { Text("Save plan for review") } }
            items(state.tasks, key = { "agent-" + it.string("id") }) { task -> TextButton({ vm.task(task.string("id")) }) { Text("${(task["proposal"] as? JsonObject)?.string("prompt")} · ${task.string("status")}") } }
            items(state.schedules, key = { "schedule-" + it.string("id") }) { schedule -> Row { Text(schedule.string("prompt"), Modifier.weight(1f)); TextButton({ vm.change("/workspace/pc/schedules/${schedule.string("id")}", "DELETE") }) { Text("Cancel schedule") } } }
            item { Text("Computer access", style = MaterialTheme.typography.titleMedium); Text("Changing access stops active computer sessions.");
            FlowRow { listOf("ask" to "Ask for every action", "ask_changes" to "Ask before changes", "full" to "Full access").forEach { (mode, label) -> FilterChip(state.pc.string("mode") == mode, { vm.change("/workspace/pc/settings", "PUT", JsonObject(state.pc.filterKeys { it in setOf("enabled", "computer_use", "mode", "allow", "deny") } + ("mode" to JsonPrimitive(mode)))) }, label = { Text(label) }, enabled = !state.busy) } }; listOf("enabled" to "PC access", "computer_use" to "Desktop control").forEach { (key, label) -> Row(verticalAlignment = Alignment.CenterVertically) { Text(label, Modifier.weight(1f)); Switch(state.pc.flag(key), { enabled -> vm.change("/workspace/pc/settings", "PUT", JsonObject(state.pc.filterKeys { it in setOf("enabled", "computer_use", "mode", "allow", "deny") } + (key to JsonPrimitive(enabled)))) }, enabled = !state.busy && state.pc.isNotEmpty()) } } }
            // Tool servers the PC's mcp.json connects: a new or changed one waits here until confirmed, as on the phone.
            state.mcp?.get("servers")?.rows()?.let { servers -> item {
                Text("Connected services", style = MaterialTheme.typography.titleSmall)
                Text("Operator-configured tool servers from the PC's mcp.json. A new or changed server waits here until you confirm it; its tool calls still ask approval one by one afterwards.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                if (servers.isEmpty()) Text("No service connections configured.")
                servers.forEach { server ->
                    val name = server.string("name")
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) { Text(name); Text(server.string("type"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary) }
                        if (server.flag("confirmed")) Text("Confirmed", style = MaterialTheme.typography.labelMedium)
                        else TextButton({ vm.change("/workspace/pc/mcp/${com.localfirst.assistant.platform.PlatformNet.encodeUrl(name)}/confirm") }, enabled = !state.busy) { Text("Confirm") }
                    }
                }
            } }
        }
    }
    approval?.let { exact -> AlertDialog(onDismissRequest = { approval = null }, title = { Text("Start this exact plan?") }, text = { Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) { Text(describePlan(exact["proposal"] as? JsonObject ?: JsonObject(emptyMap()))); Text("FRIDAY sends this request and the pages she reads to a cloud model. Account reads require the exact scopes in this plan.") } }, confirmButton = { TextButton({ vm.change("/workspace/agent/tasks/${exact.string("id")}/approve", body = buildJsonObject { put("fingerprint", exact.string("fingerprint")) }); approval = null }) { Text("Start") } }, dismissButton = { TextButton({ approval = null }) { Text("Back") } }) }
    outgoing?.let { exact -> val review = exact["review"] as? JsonObject
        AlertDialog(onDismissRequest = { outgoing = null }, title = { Text("Approve this exact action?") }, text = { SelectionContainer { Text("${exact["payload"]}\n\n$review\n\nSubmit once. An uncertain receipt requires checking provider records before another proposal.", Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) } }, confirmButton = { if (review?.flag("executable") == true) TextButton({ vm.change("/workspace/agent/actions/${exact.string("id")}/approve", body = buildJsonObject { put("fingerprint", exact.string("fingerprint")); put("review_fingerprint", review.string("review_fingerprint")) }); outgoing = null }) { Text("Approve once") } }, dismissButton = { TextButton({ outgoing = null }) { Text("Back") } })
    }
}

private data class MailPreset(
    val id: String,
    val label: String,
    val domains: Set<String>,
    val imapHost: String,
    val smtpHost: String,
    val smtpPort: String = "587",
    val appPasswordUrl: String? = null,
    val hint: String,
)

private val MAIL_PRESETS = listOf(
    MailPreset("gmail", "Gmail", setOf("gmail.com", "googlemail.com"), "imap.gmail.com", "smtp.gmail.com", "587",
        "https://myaccount.google.com/apppasswords", "Requires 2-Step Verification and a 16-character Google App Password."),
    MailPreset("icloud", "iCloud", setOf("icloud.com", "me.com", "mac.com"), "imap.mail.me.com", "smtp.mail.me.com", "587",
        "https://account.apple.com/account/manage", "Sign in to Apple Account → App-Specific Passwords → Generate one for FRIDAY."),
    MailPreset("outlook", "Outlook", setOf("outlook.com", "hotmail.com", "live.com", "msn.com"), "outlook.office365.com", "smtp-mail.outlook.com", "587",
        null, "Microsoft disabled IMAP app passwords for Outlook.com / Hotmail. Use Microsoft OAuth below for Mail + Calendar."),
    MailPreset("yahoo", "Yahoo", setOf("yahoo.com", "ymail.com", "rocketmail.com"), "imap.mail.yahoo.com", "smtp.mail.yahoo.com", "587",
        "https://login.yahoo.com/account/security/app-passwords", "Generate an App Password in Yahoo Account Security."),
    MailPreset("fastmail", "Fastmail", setOf("fastmail.com", "fastmail.fm"), "imap.fastmail.com", "smtp.fastmail.com", "587",
        "https://app.fastmail.com/settings/security/tokens", "Create an App Password with IMAP/SMTP access in Fastmail Settings."),
    MailPreset("custom", "Custom", emptySet(), "", "", "587", null, "Enter your email provider's IMAP (TLS) and optional SMTP server."),
)

private fun detectMailPreset(email: String): MailPreset? {
    val domain = email.substringAfter('@', "").trim().lowercase()
    if (domain.isBlank()) return null
    return MAIL_PRESETS.firstOrNull { domain in it.domains }
}

@Composable
fun AccountsScreen(vm: FeatureController) {
    val uri = LocalUriHandler.current
    val oauthLaunch = LocalOAuthLauncher.current
    var setup by remember { mutableStateOf<String?>(null) }; var clientId by remember { mutableStateOf("") }; var secret by remember { mutableStateOf("") }
    var removing by remember { mutableStateOf<JsonObject?>(null) }
    var selectedPresetId by remember { mutableStateOf("gmail") }
    var email by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var usernameEdited by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var host by remember { mutableStateOf("imap.gmail.com") }
    var allowSend by remember { mutableStateOf(false) }
    var smtpHost by remember { mutableStateOf("smtp.gmail.com") }
    var smtpPort by remember { mutableStateOf("587") }
    var smtpUser by remember { mutableStateOf("") }
    var smtpPassword by remember { mutableStateOf("") }
    var showAdvanced by remember { mutableStateOf(false) }
    var showOAuth by remember { mutableStateOf(false) }
    var mail by remember { mutableStateOf(true) }; var calendar by remember { mutableStateOf(true) }; var send by remember { mutableStateOf(false) }; var write by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }; var returnedState by remember { mutableStateOf("") }

    val preset = MAIL_PRESETS.firstOrNull { it.id == selectedPresetId } ?: MAIL_PRESETS.last()
    fun applyPreset(p: MailPreset) {
        selectedPresetId = p.id
        if (p.id != "custom") {
            host = p.imapHost
            smtpHost = p.smtpHost
            smtpPort = p.smtpPort
        } else {
            showAdvanced = true
        }
    }

    ServiceScreen("Accounts", vm) { state ->
        item {
            Text(
                "Connect your email in seconds. Credentials stay encrypted in your computer's local vault; sending mail or changing calendar events always requires your explicit approval.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Connected accounts first so you can immediately see & test what's already linked.
        if (state.accounts.isNotEmpty()) {
            item { Text("Connected accounts", style = MaterialTheme.typography.titleMedium) }
            itemsIndexed(state.accounts, key = { index, account -> "account-${account.string("id")}-$index" }) { _, account ->
                FridayCard(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(account.string("label"), style = MaterialTheme.typography.titleSmall)
                            Text(account.string("provider").uppercase(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton({ vm.readAccount("/workspace/agent/accounts/${account.string("id")}/mail") }) { Text("Inbox") }
                        if (account.string("provider") != "imap") TextButton({
                            val now = com.localfirst.assistant.platform.PlatformSystem.currentTimeMillis().toDouble()
                            fun encoded(value: Double) = com.localfirst.assistant.platform.PlatformNet.encodeUrl(com.localfirst.assistant.platform.PlatformTime.isoString(value))
                            vm.readAccount("/workspace/agent/accounts/${account.string("id")}/calendar?start=${encoded(now)}&end=${encoded(now + 7 * 86400000.0)}")
                        }) { Text("Calendar") }
                        TextButton({ removing = account }) { Text("Remove") }
                    }
                }
            }
        }
        // Quick 2-step email sign-in with auto-detected provider presets.
        item {
            FridayCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Quick email sign-in", style = MaterialTheme.typography.titleMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        MAIL_PRESETS.forEach { p ->
                            FilterChip(
                                selected = selectedPresetId == p.id,
                                onClick = { applyPreset(p) },
                                label = { Text(p.label, style = MaterialTheme.typography.labelMedium) },
                            )
                        }
                    }
                    Text(preset.hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (selectedPresetId == "outlook") {
                        val msProvider = state.providers.firstOrNull { it.string("provider") == "microsoft" }
                        val msConfigured = msProvider?.flag("configured") == true
                        val msFlow = state.oauth?.takeIf { it.string("provider") == "microsoft" }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (msFlow != null) {
                                msFlow.string("authorization_url").takeIf { it.startsWith("https://") }?.let { url ->
                                    Button(onClick = { if (oauthLaunch != null) oauthLaunch(url) else uri.safeOpen(url) }) { Text("Continue Microsoft sign-in ↗") }
                                }
                                TextButton(onClick = { vm.cancelOAuth(); code = ""; returnedState = "" }) { Text("Cancel") }
                            } else if (msConfigured) {
                                Button(
                                    onClick = {
                                        showOAuth = true
                                        vm.beginOAuth("microsoft", listOfNotNull("mail_read".takeIf { mail }, "calendar_read".takeIf { calendar }, "mail_send".takeIf { send }, "calendar_write".takeIf { write }))
                                    },
                                    enabled = !state.busy && state.oauth == null,
                                ) { Text("Sign in with Microsoft") }
                            } else {
                                Button(onClick = { setup = "microsoft"; showOAuth = true }) { Text("Set up Microsoft sign-in") }
                            }
                            if (msConfigured && msFlow == null) TextButton(onClick = { setup = "microsoft" }) { Text("Edit Client ID") }
                        }
                    } else {
                    preset.appPasswordUrl?.let { url ->
                        OutlinedButton(onClick = { uri.safeOpen(url) }) { Text("Get ${preset.label} App Password ↗") }
                    }
                    OutlinedTextField(
                        value = email,
                        onValueChange = { next ->
                            val trimmed = next.take(320)
                            email = trimmed
                            if (!usernameEdited) username = trimmed.trim()
                            detectMailPreset(trimmed)?.let { detected ->
                                if (detected.id != selectedPresetId) applyPreset(detected)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Email address") },
                        placeholder = { Text("you@${preset.domains.firstOrNull() ?: "example.com"}") },
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it.take(1024) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("App password") },
                        visualTransformation = if (showPassword) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            TextButton(onClick = { showPassword = !showPassword }) {
                                Text(if (showPassword) "Hide" else "Show", style = MaterialTheme.typography.labelSmall)
                            }
                        },
                    )
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f)) {
                            Text("Allow sending mail (SMTP)", style = MaterialTheme.typography.bodyMedium)
                            Text("Still asks for your confirmation before sending.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = allowSend, onCheckedChange = { allowSend = it })
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { showAdvanced = !showAdvanced }) {
                            Text(if (showAdvanced) "Hide server settings" else "Server settings (${host.ifBlank { "custom" }})")
                        }
                        val effectiveUser = username.ifBlank { email }.trim()
                        val effectiveSmtp = if (allowSend) smtpHost.trim() else ""
                        val canConnect = !state.busy && email.trim().contains('@') && effectiveUser.isNotBlank() &&
                            host.trim().isNotBlank() && password.isNotBlank() &&
                            (effectiveSmtp.isBlank() || smtpPort.toIntOrNull() in 1..65535)
                        Button(
                            onClick = {
                                val cleanPass = password.replace(" ", "").takeIf { selectedPresetId == "gmail" } ?: password
                                vm.change("/workspace/agent/accounts/imap", body = buildJsonObject {
                                    put("email", email.trim())
                                    put("username", effectiveUser)
                                    put("password", cleanPass)
                                    put("imap_host", host.trim())
                                    if (effectiveSmtp.isNotBlank()) {
                                        put("smtp_host", effectiveSmtp)
                                        put("smtp_port", smtpPort.toInt())
                                        put("smtp_username", smtpUser.ifBlank { effectiveUser }.trim())
                                        put("smtp_password", smtpPassword.ifBlank { cleanPass })
                                    }
                                })?.invokeOnCompletion { password = ""; smtpPassword = "" }
                            },
                            enabled = canConnect,
                        ) { Text("Connect") }
                    }
                    if (showAdvanced) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        OutlinedTextField(host, { host = it.take(253) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("IMAP server (TLS)") })
                        OutlinedTextField(username, { username = it.take(320); usernameEdited = it.isNotBlank() }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("IMAP username (defaults to email)") })
                        if (allowSend) {
                            OutlinedTextField(smtpHost, { smtpHost = it.take(253) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("SMTP server") })
                            OutlinedTextField(smtpPort, { smtpPort = it.take(5) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("SMTP port (usually 587)") })
                            OutlinedTextField(smtpUser, { smtpUser = it.take(320) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("SMTP username (optional)") })
                            OutlinedTextField(smtpPassword, { smtpPassword = it.take(1024) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("SMTP password (optional)") }, visualTransformation = PasswordVisualTransformation())
                        }
                    }
                    }
                }
            }
        }
        // OAuth section (for Google / Microsoft Calendar + Mail).
        if (state.providers.isNotEmpty() || state.oauth != null) {
            item {
                FridayCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Google & Microsoft OAuth", style = MaterialTheme.typography.titleMedium)
                                Text("Needed for cloud Calendar sync, or OAuth-only mail.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(onClick = { showOAuth = !showOAuth }) { Text(if (showOAuth || state.oauth != null) "Hide" else "Set up") }
                        }
                        if (showOAuth || state.oauth != null) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                FilterChip(selected = mail, onClick = { mail = !mail }, label = { Text("Read mail") })
                                FilterChip(selected = calendar, onClick = { calendar = !calendar }, label = { Text("Read calendar") })
                                FilterChip(selected = send, onClick = { send = !send }, label = { Text("Send mail") })
                                FilterChip(selected = write, onClick = { write = !write }, label = { Text("Write calendar") })
                            }
                            state.providers.forEach { provider ->
                                val name = provider.string("provider")
                                val configured = provider.flag("configured")
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                    Column(Modifier.weight(1f)) {
                                        Text(name.replaceFirstChar(Char::uppercase), style = MaterialTheme.typography.titleSmall)
                                        Text(if (configured) "Ready to sign in" else "Needs OAuth Client ID", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        TextButton({ setup = name }) { Text(if (configured) "Edit app" else "Configure") }
                                        Button(
                                            onClick = { vm.beginOAuth(name, listOfNotNull("mail_read".takeIf { mail }, "calendar_read".takeIf { calendar }, "mail_send".takeIf { send }, "calendar_write".takeIf { write })) },
                                            enabled = !state.busy && configured && (mail || calendar || send || write) && state.oauth == null,
                                        ) { Text("Sign in") }
                                    }
                                }
                            }
                            state.oauth?.let { flow ->
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                                flow.string("authorization_url").takeIf { it.startsWith("https://") }?.let { url ->
                                    Button({ if (oauthLaunch != null) oauthLaunch(url) else uri.safeOpen(url) }) { Text("Open provider sign-in ↗") }
                                } ?: Text("Complete sign-in in the Android authorization dialog.")
                                OutlinedTextField(code, { code = it.take(8192) }, Modifier.fillMaxWidth(), label = { Text("Authorization code") }, visualTransformation = PasswordVisualTransformation())
                                OutlinedTextField(returnedState, { returnedState = it.take(128) }, Modifier.fillMaxWidth(), label = { Text("State from provider redirect") })
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button({ vm.finishOAuth(code, returnedState)?.invokeOnCompletion { code = ""; returnedState = "" } }, enabled = code.isNotBlank() && returnedState.isNotBlank() && !state.busy) { Text("Complete sign-in") }
                                    TextButton({ vm.cancelOAuth(); code = ""; returnedState = "" }) { Text("Cancel") }
                                }
                            }
                        }
                    }
                }
            }
        }
        state.accountContent?.let { content ->
            itemsIndexed(content["messages"]?.rows().orEmpty(), key = { index, message -> "mail-${message.string("id")}-$index" }) { _, message -> TextButton({ vm.readAccount("/workspace/agent/accounts/${content.string("account_id")}/mail/" + com.localfirst.assistant.platform.PlatformNet.encodeUrl(message.string("id"))) }) { Text("${message.string("subject")} · ${message.string("from")}") } }
            (content["message"] as? JsonObject)?.let { message -> item { Text(message.string("subject"), style = MaterialTheme.typography.titleLarge); SelectionContainer { Text(message.string("body")) } } }
            itemsIndexed(content["events"]?.rows().orEmpty(), key = { index, event -> "event-${event.string("id")}-$index" }) { _, event -> Text("${event.string("title")} · ${event["start"]} · ${event.string("location")}") }
        }
    }
    setup?.let { provider ->
        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
        val consoleUrl = if (provider == "google") "https://console.cloud.google.com/apis/credentials" else "https://portal.azure.com/#view/Microsoft_AAD_RegisteredApps/ApplicationsListBlade"
        val msRedirect = "msauth://com.localfirst.assistant/k%2B71zY1PlQ%2Ba2Hd9Wur3tSmBEcI%3D"
        AlertDialog(
            onDismissRequest = { setup = null; secret = "" },
            title = { Text("Configure ${provider.replaceFirstChar(Char::uppercase)} OAuth") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (provider == "microsoft") {
                        Text("1. Open Azure App Registrations → New registration.\n2. Choose \"Personal Microsoft accounts\" (or Accounts in any org + personal).\n3. Under Redirect URI, pick Public client/native (mobile & desktop) and paste the Android redirect URI below.\n4. Copy the Application (client) ID and paste it here (no secret needed).", style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TextButton(onClick = { uri.safeOpen(consoleUrl) }) { Text("Open Azure ↗") }
                            TextButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(msRedirect)) }) { Text("Copy redirect URI") }
                        }
                    } else {
                        Text("Paste your desktop OAuth Client ID and secret from Google Cloud Console.", style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { uri.safeOpen(consoleUrl) }) { Text("Open Google Console ↗") }
                    }
                    OutlinedTextField(clientId, { clientId = it.take(300) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Client ID") })
                    if (provider == "google") OutlinedTextField(secret, { secret = it.take(500) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Client secret") }, visualTransformation = PasswordVisualTransformation())
                }
            },
            confirmButton = { TextButton({ vm.cancelOAuth(); code = ""; returnedState = ""; vm.change("/workspace/agent/accounts/config/$provider", body = buildJsonObject { put("client_id", clientId.trim()); if (provider == "google") put("client_secret", secret.trim()) }); secret = ""; setup = null }, enabled = clientId.isNotBlank()) { Text("Save") } },
            dismissButton = { TextButton({ secret = ""; setup = null }) { Text("Cancel") } },
        )
    }
    removing?.let { account -> AlertDialog(onDismissRequest = { removing = null }, title = { Text("Remove ${account.string("label")}?") }, text = { Text("Provider grants can also be revoked in the provider’s account settings.") }, confirmButton = { TextButton({ vm.change("/workspace/agent/accounts/${account.string("id")}", "DELETE"); removing = null }) { Text("Remove") } }, dismissButton = { TextButton({ removing = null }) { Text("Cancel") } }) }
}

private fun describePlan(proposal: JsonObject): String = buildString {
    append(proposal.string("prompt"))
    (proposal["plan"] as? JsonArray)?.forEachIndexed { index, step -> append("\n${index + 1}. ${step.jsonPrimitive.content}") }
    (proposal["schedule"] as? JsonObject)?.let { schedule ->
        val seconds = schedule.string("run_at").toDoubleOrNull()
        append("\nStarts: " + seconds?.let { com.localfirst.assistant.platform.PlatformTime.displayString(it * 1000) })
        val interval = schedule.string("interval_seconds").toIntOrNull() ?: 0
        if (interval > 0) append("\nEvery ${interval / 3600} hours · ${schedule.string("max_runs")} runs")
    }
    proposal["data_scopes"]?.rows()?.forEach { read -> append("\nAccount ${read.string("account_id")}: ${read.string("kind")} · up to ${read.string("limit")} records") }
}
