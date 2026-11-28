package com.localfirst.assistant.ui

import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.serialization.json.jsonPrimitive

import android.app.Application
import android.content.Context
import com.localfirst.assistant.conversation.KnowledgeStore
import com.localfirst.assistant.conversation.Knowledge
import com.localfirst.assistant.conversation.AssistantProject
import com.localfirst.assistant.conversation.search
import com.localfirst.assistant.workspace.*
import com.localfirst.assistant.client.withProject
import org.json.JSONArray
import org.json.JSONObject
import android.net.Uri
import com.localfirst.assistant.attachments.AttachmentImporter
import com.localfirst.assistant.conversation.ChatPrivacy
import com.localfirst.assistant.conversation.Attachment
import com.localfirst.assistant.conversation.AttachmentKind
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.localfirst.assistant.AssistantPrompts
import com.localfirst.assistant.conversation.ConversationSession
import com.localfirst.assistant.conversation.ConversationStore
import com.localfirst.assistant.conversation.ConversationSummary
import com.localfirst.assistant.conversation.ConversationTitles
import com.localfirst.assistant.conversation.FileConversationStore
import com.localfirst.assistant.conversation.Message
import com.localfirst.assistant.conversation.StoredConversation
import com.localfirst.assistant.conversation.TurnOutcome
import com.localfirst.assistant.model.ModelProvider
import com.localfirst.assistant.model.OpenAiCompatibleConfig
import com.localfirst.assistant.model.OpenAiCompatibleModelProvider
import com.localfirst.assistant.search.HttpSearchService
import com.localfirst.assistant.search.SearchServiceConfig
import com.localfirst.assistant.settings.ServerSettings
import com.localfirst.assistant.settings.ServerSettingsStore
import com.localfirst.assistant.phone.AndroidPhoneActions
import com.localfirst.assistant.tools.AndroidMediaVolume
import com.localfirst.assistant.tools.SetMediaVolumeTool
import com.localfirst.assistant.tools.ToolConfirmer
import com.localfirst.assistant.tools.ToolRegistry
import com.localfirst.assistant.tools.workspaceTools
import com.localfirst.assistant.tools.GroundedWebSearchTool
import com.localfirst.assistant.tools.phone.phoneTools
import com.localfirst.assistant.voice.ScreenContextService
import com.localfirst.assistant.voice.VoiceForegroundService
import com.localfirst.assistant.voice.VoiceBubbleService
import com.localfirst.assistant.car.CarMessaging
import com.localfirst.assistant.voice.SpeechText
import com.localfirst.assistant.voice.VoiceReplies
import com.localfirst.assistant.voice.VoiceController
import com.localfirst.assistant.voice.VoiceEngines
import com.localfirst.assistant.voice.VoiceUiState
import java.io.File
import java.time.ZonedDateTime
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val MEMORY_PAGE = 50
private const val MEMORY_PAGE_MAX = 200 // the PC caps one request at 200

data class ChatUiState(
    val dashboard: DashboardState = DashboardState(),
    val voiceError: String? = null,
    /** Listening for one spoken message to type into the composer. */
    val dictating: Boolean = false,
    /** Null until the first message of a new chat is saved. */
    val conversationId: String? = null,
    val privacy: ChatPrivacy = ChatPrivacy(),
    val groundingStatus: String? = null,
    val groundingSources: List<com.localfirst.assistant.tools.SourceLink> = emptyList(),
    val groundingResearchAvailable: Boolean = false,
    val title: String = ConversationTitles.NEW_CHAT,
    val messages: List<Message> = emptyList(),
    /** The message snapshot has been updated for this turn, after memory/search preparation. */
    val turnMessagesReady: Boolean = false,
    val draft: String = "",
    val projectId: String? = null,
    val historyQuery: String = "",
    val showWorkspace: Boolean = false,
    val workspaceDestination: WorkspaceDestination = WorkspaceDestination.SETTINGS,
    val workspaceProjectId: String? = null,
    val knowledge: Knowledge = Knowledge(),
    val workspaceBusy: Boolean = false,
    val workspaceStatus: String? = null,
    val workspaceError: String? = null,
    val tasks: List<BackgroundTask> = emptyList(),
    val connectedAccounts: List<JSONObject> = emptyList(),
    val accountProviders: List<JSONObject> = emptyList(),
    val oauthFlow: JSONObject? = null,
    val oauthLaunched: Boolean = false,
    val oauthCompleting: Boolean = false,
    val oauthResolutionFlow: String? = null,
    val accountContent: JSONObject? = null,
    val pcStatus: JSONObject? = null,
    val pcSessions: List<JSONObject> = emptyList(),
    val pcSchedules: List<JSONObject> = emptyList(),
    /** Operator MCP service connections with their phone-confirmation state, if the PC reports them. */
    val pcMcp: JSONObject? = null,
    val pcSessionId: String? = null,
    val pcSession: JSONObject? = null,
    /** Full views for PC sessions linked from this chat's tool results, keyed by session id. */
    val pcChat: Map<String, JSONObject> = emptyMap(),
    val pcScreen: String? = null,
    val pcScreenAt: Long = 0,
    val pcBusy: Boolean = false,
    val pcError: String? = null,
    val agentTasks: List<JSONObject> = emptyList(),
    val agentTask: JSONObject? = null,
    val agentEvents: List<JSONObject> = emptyList(),
    val agentEventAfter: Long = 0,
    val agentReady: Boolean = false,
    val agentOutgoingReady: Boolean = false,
    val agentOutgoingBusy: Boolean = false,
    val agentDetail: String = "Connecting to FRIDAY’s computer…",
    /** Task to show when FRIDAY's screen opens; null shows her home. */
    val fridayTaskId: String? = null,
    /** What FRIDAY's computer is doing right now. */
    val fridayLive: FridayLive? = null,
    val workspaceFiles: List<WorkspaceFile> = emptyList(),
    val syncConflicts: List<SyncConflict> = emptyList(),
    val briefPreferences: JSONObject? = null,
    val dailyBrief: JSONObject? = null,
    val briefFollowups: List<JSONObject> = emptyList(),
    val briefProposals: List<JSONObject> = emptyList(),
    val weatherLocations: List<JSONObject> = emptyList(),
    val memorySummary: JSONObject? = null,
    val pcMemories: List<JSONObject> = emptyList(),
    val pcMemoriesMore: Boolean = false,
    val memorySituations: List<JSONObject> = emptyList(),
    val memorySuggestions: List<JSONObject> = emptyList(),
    val importPreview: JSONObject? = null,
    val archiveSources: List<JSONObject> = emptyList(),
    val archiveQuery: String = "",
    val archiveOffset: Int = 0,
    val archiveSource: JSONObject? = null,
    val memoryEdit: JSONObject? = null,
    val recallSources: List<JSONObject> = emptyList(),
    val recallStatus: String? = null,
    val imageMode: Boolean = false,
    val imageSettings: com.localfirst.assistant.workspace.ImageSettings = com.localfirst.assistant.workspace.ImageSettings(),
    val imageJobs: List<JSONObject> = emptyList(),
    val imageStatus: String? = null,
    /** Index of the user message being edited, if any. */
    val editingIndex: Int? = null,
    /** An answer open in the canvas editor, if any. */
    val canvas: CanvasDoc? = null,
    val busy: Boolean = false,
    val error: String? = null,
    val conversations: List<ConversationSummary> = emptyList(),
    val settings: ServerSettings = ServerSettings(),
    val showSettings: Boolean = false,
    val settingsError: String? = null,
    val localModels: List<com.localfirst.assistant.client.LocalModel> = emptyList(),
    val activeLocalModel: String? = null,
    val switchingModel: String? = null,
    /** A tool call waiting for the user to approve or deny it. */
    val pendingApproval: PendingApproval? = null,
    /** Files attached to the message being written. */
    val draftAttachments: List<DraftAttachment> = emptyList(),
) {
    val canSend: Boolean get() {
        val editingAttachments = (messages.getOrNull(editingIndex ?: -1) as? Message.User)?.attachments.orEmpty()
        return !busy && !workspaceBusy && draftAttachments.all { it.status == DraftStatus.READY && it.attachment != null } &&
            (draft.isNotBlank() || draftAttachments.isNotEmpty() || editingAttachments.isNotEmpty())
    }
}

enum class DraftStatus { READING, READY, FAILED }

data class DraftAttachment(
    val id: String,
    val name: String,
    val kind: AttachmentKind,
    val status: DraftStatus,
    val attachment: Attachment? = null,
    val error: String? = null,
)

/** The running task's latest step and page, read from its events. */
data class FridayLive(val taskId: String, val activity: String, val screenshotId: String?, val screenshotUrl: String?, val lastSeq: Long)

/** One refresh of the native PC agent: status, sessions, schedules, and the open session's view. */
private data class PcSnapshot(val status: org.json.JSONObject, val sessions: List<org.json.JSONObject>, val schedules: List<org.json.JSONObject>, val view: org.json.JSONObject?)

data class PendingApproval(
    val toolName: String,
    val prompt: String,
    val approveLabel: String = "Approve",
    /** A third, remembered choice ("Always allow"), when the question offers one. */
    val alwaysLabel: String? = null,
    val title: String = "Allow this?",
)

/** How the user answered an approval card. */
enum class ApprovalAnswer { DENY, ALLOW, ALWAYS }

/** A document drafted from an answer: edited on the phone, saved to files. */
typealias CanvasDoc = com.localfirst.assistant.client.CanvasDoc

class ChatViewModel(
    private val settingsStore: ServerSettingsStore,
    private val conversationStore: ConversationStore,
    private val toolRegistry: ToolRegistry,
    private val providers: (ServerSettings) -> ModelProvider,
    private val onSettingsSaved: (ServerSettings) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val voiceEngines: VoiceEngines? = null,
    private val attachments: AttachmentImporter? = null,
    private val knowledgeStore: KnowledgeStore? = null,
    private val workspace: WorkspaceClient? = null,
    private val chatSync: ChatSync? = null,
    private val backups: BackupService? = null,
    private val app: Application? = null,
    /** Codex-style phone use: per-conversation sessions and the driver behind them. */
    private val phoneUse: com.localfirst.assistant.phone.PhoneUseController? = null,
    private val phoneUseDriver: com.localfirst.assistant.tools.phoneuse.PhoneUseDriver? = null,
    /** Appearance preferences; interactive answers can be turned off there. */
    private val appearance: () -> com.localfirst.assistant.settings.AppearanceSettings = { com.localfirst.assistant.settings.AppearanceSettings() },
) : ViewModel() {
    /** Interface replies (Intelligent UI): runtimes, saved state and images. */
    internal val genUiSessions = com.localfirst.assistant.ui.genui.GenUiSessions(app?.let { File(it.filesDir, "genui-state") })
    private val genUiImages = app?.let { com.localfirst.assistant.ui.genui.GenUiImageService(it, settingsStore::load) }

    private fun sharedWorkspace() = com.localfirst.assistant.client.WorkspaceRepository(
        com.localfirst.assistant.workspace.ClientGateway(workspace ?: error("Computer unavailable.")))
    internal val features = com.localfirst.assistant.client.FeatureController(object : com.localfirst.assistant.client.WorkspaceGateway {
        override fun connect(baseUrl: String, token: String) { error("Use native connection settings") }
        override fun lock() {}
        override suspend fun request(path: String, method: String, body: kotlinx.serialization.json.JsonObject?) =
            com.localfirst.assistant.client.wireJson.parseToJsonElement((workspace ?: error("Computer unavailable")).request(path, method, body?.let { JSONObject(it.toString()) }))
    }, viewModelScope, drafts = app?.let { context -> object : com.localfirst.assistant.artifacts.ArtifactDrafts {
        private fun file(id: String): File { require(Regex("[a-f0-9]{32}").matches(id)); return File(context.filesDir, "artifact-drafts/$id.json") }
        override fun read(id: String): kotlinx.serialization.json.JsonObject? = runCatching { com.localfirst.assistant.client.wireJson.parseToJsonElement(file(id).readText()) as kotlinx.serialization.json.JsonObject }.getOrNull()
        override fun write(id: String, draft: kotlinx.serialization.json.JsonObject?) {
            val target = file(id)
            if (draft == null) { target.delete(); return }
            target.parentFile?.mkdirs()
            val temporary = File(target.parentFile, "$id.tmp"); temporary.writeText(draft.toString())
            check(temporary.renameTo(target)) { "Could not save draft recovery" }
        }
    } })
    /** Decoded workspace images by path and size; galleries scroll tiles in and out of view, and each decode costs. */
    private val featureImages = object : android.util.LruCache<String, androidx.compose.ui.graphics.ImageBitmap>(
        (Runtime.getRuntime().maxMemory() / 8).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) {
        override fun sizeOf(key: String, value: androidx.compose.ui.graphics.ImageBitmap) = value.width * value.height * 4
    }
    internal suspend fun loadFeatureImage(path: String, maxEdge: Int): androidx.compose.ui.graphics.ImageBitmap? {
        val key = "$path@$maxEdge"
        featureImages.get(key)?.let { return it }
        return decodeFeatureImage(path, maxEdge)?.also { featureImages.put(key, it) }
    }
    private suspend fun decodeFeatureImage(path: String, maxEdge: Int): androidx.compose.ui.graphics.ImageBitmap? = withContext(Dispatchers.IO) {
        val file = when {
            path.startsWith("/workspace/files/") -> loadImage(path.substringAfterLast('/'))
            path == "/workspace/pc/screenshot" -> (workspace ?: error("Computer unavailable")).downloadPcScreenshot(File(app?.cacheDir ?: error("Preview unavailable"), "pc-preview.png"))
            path.startsWith("/workspace/agent/tasks/") -> loadAgentScreenshot(path.split('/')[4], path.substringAfterLast('/'))
            Regex("/workspace/videos/[a-f0-9]{32}/poster").matches(path) -> File(app?.cacheDir ?: error("Preview unavailable"), "video-posters/${path.split('/')[3]}.jpg").also { file ->
                if (!file.isFile) (workspace ?: error("Computer unavailable")).downloadPath(path, file, 4 * 1024 * 1024)
            }
            else -> return@withContext null
        }
        // Decode no larger than needed: a gallery tile asks for a few hundred pixels, the viewer for up to 2048.
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge.coerceIn(64, 4096)) sample *= 2
        android.graphics.BitmapFactory.decodeFile(file.absolutePath, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
    }
    /** A saved video as a cached file the platform player can open; videos are never part of an incognito chat. */
    internal suspend fun loadFeatureVideo(path: String): String? = withContext(Dispatchers.IO) {
        val id = Regex("/workspace/files/([a-f0-9]{32})").matchEntire(path)?.groupValues?.get(1) ?: return@withContext null
        val file = File(app?.cacheDir ?: error("Playback unavailable"), "videos/$id.mp4")
        if (!file.isFile) (workspace ?: error("Computer unavailable")).download(id, file)
        android.net.Uri.fromFile(file).toString()
    }
    /** The Code workspace: GitHub repositories on the PC, kept apart from chat state. */
    val code = com.localfirst.assistant.ui.code.CodeWorkspace(viewModelScope,
        request = { path, method, body -> (workspace ?: error("Computer unavailable")).request(path, method, body?.let { JSONObject(it.toString()) }) },
        remembered = app?.let { context ->
            object : com.localfirst.assistant.ui.code.CodeWorkspace.Remembered {
                private val prefs = context.getSharedPreferences("code", Context.MODE_PRIVATE)
                override var project: String?
                    get() = prefs.getString("project", null)
                    set(value) { prefs.edit().putString("project", value).apply() }
            }
        } ?: com.localfirst.assistant.ui.code.CodeWorkspace.Remembered.None)

    /** Opens Code, at [taskId] when given. It saves work on the PC, so incognito chats can't use it. */
    fun openCode(taskId: String? = null) {
        if (_state.value.privacy.incognito) { _state.update { it.copy(error = "Code isn't available in incognito. Leave incognito to work on your repositories.") }; return }
        code.open(taskId)
    }

    /** Interface replies key their saved state by conversation; a new chat is a draft until saved. */
    private val genUiConversation: String get() = _state.value.conversationId ?: if (_state.value.privacy.incognito) "incognito" else "draft"

    internal fun genUiHost(bindings: Map<String, Any?>): com.localfirst.assistant.ui.genui.GenUiHost? =
        if (!appearance().interactiveAnswers) null
        else com.localfirst.assistant.ui.genui.GenUiHost(genUiSessions, genUiImages, genUiConversation, bindings, ::sendInterfaceMessage)

    /** A button in an interface reply sends text as the user's next message (GenUI.issueNewTurn). */
    private fun sendInterfaceMessage(text: String): Boolean {
        if (_state.value.busy || _state.value.workspaceBusy) return false
        sendSuggestion(text)
        return true
    }

    private var approval: CompletableDeferred<ApprovalAnswer>? = null

    /** Shows [card] and suspends the turn until the user answers it. Stop cancels it. */
    private suspend fun ask(card: PendingApproval, carQuestion: String): ApprovalAnswer {
        val answer = CompletableDeferred<ApprovalAnswer>()
        approval = answer
        _state.update { it.copy(pendingApproval = card) }
        if (carTurn) app?.let { CarMessaging.showReply(it, carQuestion) }
        return try {
            answer.await()
        } finally {
            approval = null
            _state.update { it.copy(pendingApproval = null) }
        }
    }

    private val confirmer = ToolConfirmer { request ->
        ask(
            PendingApproval(request.toolName, request.prompt),
            SpeechText.fromMarkdown(request.prompt) + " Should I go ahead? Reply yes or no.",
        ) != ApprovalAnswer.DENY
    }

    /** Asks whether FRIDAY may use an app, as Codex asks before using an app on the computer. */
    private suspend fun askPhoneApp(target: com.localfirst.assistant.tools.phoneuse.PhoneApp): com.localfirst.assistant.tools.phoneuse.AccessDecision {
        val answer = ask(
            PendingApproval(
                toolName = "get_app_state",
                title = "Allow FRIDAY to use ${target.label}?",
                prompt = "FRIDAY will see ${target.label}'s screen and can tap, type and scroll in it for this request. It asks again before sending, buying or deleting anything.",
                approveLabel = "Allow in this chat",
                alwaysLabel = "Always allow",
            ),
            "Can I use ${target.label} on your phone? Reply yes or no.",
        )
        return when (answer) {
            ApprovalAnswer.DENY -> com.localfirst.assistant.tools.phoneuse.AccessDecision.DENY
            ApprovalAnswer.ALLOW -> com.localfirst.assistant.tools.phoneuse.AccessDecision.ALLOW_FOR_CONVERSATION
            ApprovalAnswer.ALWAYS -> com.localfirst.assistant.tools.phoneuse.AccessDecision.ALWAYS_ALLOW
        }
    }

    /** Asks before a consequential tap, like Codex's review of risky computer actions. */
    private suspend fun reviewPhoneAction(target: com.localfirst.assistant.tools.phoneuse.PhoneApp, description: String): Boolean =
        ask(
            PendingApproval(toolName = "click", title = "Allow this in ${target.label}?", prompt = description, approveLabel = "Allow"),
            "$description Should I go ahead? Reply yes or no.",
        ) != ApprovalAnswer.DENY

    private fun newPhoneUseSession() = phoneUse?.newConversation(::askPhoneApp, ::reviewPhoneAction)

    private var provider: ModelProvider = providers(settingsStore.load())
    /**
     * Whether the server says the model bounds the context window itself (ORCHID), in which
     * case chat history is sent whole and never pre-trimmed. Defaults to false: until the
     * server answers, FRIDAY keeps its safety trim, which is always safe.
     */
    private var contextManaged = false
    private var session: ConversationSession = newSession(emptyList())
    private var turnJob: Job? = null
    private var foregroundBeat: Job? = null
    private val foregroundId = UUID.randomUUID().toString()
    private fun holdForeground() {
        if (foregroundBeat?.isActive == true || workspace == null) return
        foregroundBeat = viewModelScope.launch {
            try {
                while (_state.value.busy || voice?.active == true) {
                    runCatching { workspace.request("/workspace/foreground", "POST", JSONObject().put("id", foregroundId).put("active", true), timeoutMs = 3000) }
                    kotlinx.coroutines.delay(15000)
                }
            } finally {
                withContext(NonCancellable) { runCatching { workspace.request("/workspace/foreground", "POST", JSONObject().put("id", foregroundId).put("active", false), timeoutMs = 3000) } }
            }
        }
    }
    private var createdAt: Long = 0
    private val _state = MutableStateFlow(ChatUiState(settings = settingsStore.load()))
    private var dashboardJob: Job? = null
    private var dashboardGeneration = 0L
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    private var carVoiceSession = false
    val carVoiceActive: Boolean get() = carVoiceSession
    private var voiceStartJob: Job? = null

    private val voice = voiceEngines?.let { engines ->
        VoiceController(
            scope = viewModelScope,
            selectIo = { engines.select(_state.value.settings, forcePhoneMic = carVoiceSession) },
            chat = state,
            view = { s -> com.localfirst.assistant.voice.VoiceTurn(s.messages, s.busy, s.turnMessagesReady,
                s.pendingApproval?.let { com.localfirst.assistant.voice.VoiceApproval(it.toolName + "\n" + it.title, it.prompt) }) },
            submit = ::submitSpoken,
            resubmit = ::resubmitSpoken,
            stopTurn = ::stop,
            answerApproval = ::answerApproval,
            bargeInEnabled = { _state.value.settings.voiceBargeIn },
        )
    }

    /** Null when voice mode is closed. */
    val voiceState: StateFlow<VoiceUiState?> = voice?.state ?: MutableStateFlow(null)

    private var automaticSync: Job? = null
    init {
        app?.getSharedPreferences("brief-privacy", Context.MODE_PRIVATE)?.edit()?.putBoolean("incognito", false)?.apply()
        refreshConversationList()
        _state.update { it.copy(knowledge = runCatching { knowledgeStore?.load() }.getOrNull() ?: Knowledge()) }
        workspace?.let { client ->
            _state.update { it.copy(imageSettings = client.imageSettings.load(client.serverIdentity)) }
            viewModelScope.launch { client.imageStatus.collect { status -> _state.update { it.copy(imageStatus = status) } } }
            refreshContextCapability(client)
            refreshLocalModels(client)
        }
        if (app != null) viewModelScope.launch {
            voiceState.collect { it ?: run { VoiceForegroundService.stop(app); VoiceBubbleService.stop(app) } }
        }
        // Stop on the "FRIDAY is using …" banner stops the turn, wherever the user is.
        viewModelScope.launch { com.localfirst.assistant.phone.PhoneUseSignals.stop.collect { stop() } }
        newPhoneUseSession()
        syncWakeWord()
        startAutomaticSync()
    }

    private fun startAutomaticSync() {
        if (chatSync == null || automaticSync?.isActive == true) return
        automaticSync = viewModelScope.launch {
            while (true) {
                val current = _state.value
                val reachable = !current.privacy.incognito && current.settings.searchBaseUrl.isNotBlank() && current.settings.searchApiKey.isNotBlank()
                if (reachable && !current.busy && !current.workspaceBusy) runChatSync(automatic = true)?.join()
                val started = System.currentTimeMillis()
                // Returns as soon as the computer reports a change, so another client's edit arrives without waiting out
                // the timer. This phone's own edits are still sent at least every 15 seconds.
                if (!reachable) delay(15000)
                else try { chatSync.awaitRemoteChange(15) } catch (e: CancellationException) { throw e } catch (e: Exception) { delay(15000) }
                // A change that cannot be synced yet (a chat is streaming) must not turn this into a tight loop.
                delay((3000 - (System.currentTimeMillis() - started)).coerceAtLeast(0))
            }
        }
    }

    /** Starts or stops the "Hey FRIDAY" listener to match the saved setting. */
    private fun syncWakeWord() {
        val context = app ?: return
        if (_state.value.settings.wakeWord &&
            com.localfirst.assistant.phone.PermissionBroker.isGranted(context, android.Manifest.permission.RECORD_AUDIO)) {
            com.localfirst.assistant.voice.WakeWordService.start(context)
            // The listener rests through the Dashboard's quiet hours; keep the phone's copy of them current.
            viewModelScope.launch(Dispatchers.IO) {
                val settings = runCatching { workspace?.request("/workspace/agent/briefing/settings")?.let(::JSONObject) }.getOrNull()
                if (settings != null) com.localfirst.assistant.voice.WakeQuietHours.save(context, settings.optString("quiet_start"), settings.optString("quiet_end"))
            }
        } else {
            com.localfirst.assistant.voice.WakeWordService.stop(context)
        }
    }

    fun onDraftChange(value: String) {
        if (_state.value.workspaceBusy) return
        _state.update { it.copy(draft = value) }
    }

    private val sessionDrafts = com.localfirst.assistant.client.SessionDrafts<DraftAttachment>()
    private var beforeEdit: com.localfirst.assistant.client.ComposerDraft<DraftAttachment>? = null
    private val attachmentJobs = mutableMapOf<String, Job>()
    private fun composer(s: ChatUiState) = com.localfirst.assistant.client.ComposerDraft(s.draft, s.draftAttachments, s.imageMode)

    private fun parkDraft() {
        val current = _state.value
        if (!current.privacy.incognito) {
            sessionDrafts.put(current.conversationId, current.projectId,
                com.localfirst.assistant.client.DraftSnapshot(composer(current), current.editingIndex, beforeEdit))
            beforeEdit = null
            _state.update { it.copy(draftAttachments = emptyList()) }
        } else discardComposer()
    }

    private fun restoreDraft(id: String?, project: String?) {
        val saved = sessionDrafts.take(id, project)
        beforeEdit = saved?.beforeEdit
        _state.update { it.copy(draft = saved?.composer?.text.orEmpty(), draftAttachments = saved?.composer?.attachments.orEmpty(),
            imageMode = saved?.composer?.imageMode ?: false, editingIndex = saved?.editingIndex) }
    }

    private fun discardComposer() {
        val owned = _state.value.draftAttachments + beforeEdit?.attachments.orEmpty()
        owned.forEach { attachmentJobs.remove(it.id)?.cancel() }
        val files = owned.mapNotNull { it.attachment }
        beforeEdit = null
        _state.update { it.copy(draft = "", draftAttachments = emptyList(), editingIndex = null) }
        attachments?.delete(files.distinctBy { it.id })
    }

    private fun finishAttachment(id: String, result: Result<Attachment>) {
        fun updated(d: DraftAttachment) = result.fold(
            { d.copy(status = DraftStatus.READY, attachment = it) },
            { d.copy(status = DraftStatus.FAILED, error = it.message ?: "Couldn't attach ${d.name}.") })
        var owned = false
        _state.update { state -> state.copy(draftAttachments = state.draftAttachments.map {
            if (it.id == id) { owned = true; updated(it) } else it
        }) }
        beforeEdit = beforeEdit?.let { previous -> previous.copy(attachments = previous.attachments.map {
            if (it.id == id) { owned = true; updated(it) } else it
        }) }
        owned = sessionDrafts.updateAttachment({ it.id == id }, ::updated) || owned
        if (!owned) result.getOrNull()?.let { attachments?.delete(listOf(it)) }
    }

    // ---- sending -------------------------------------------------------------

    fun send() {
        val current = _state.value
        val draft = if (current.imageMode && current.editingIndex == null) "Generate an image: ${current.draft}" else current.draft
        if (!current.canSend) return
        if (!settingsReady()) return
        val editing = current.editingIndex
        pendingRecallQuery = draft
        val ready = current.draftAttachments.mapNotNull { it.attachment } + if (editing == null) listOfNotNull(app?.let { ScreenContextService.snapshot(it, _state.value.privacy.incognito) }) else emptyList()
        val consume = {
            val saved = if (editing != null) beforeEdit else null
            beforeEdit = null
            _state.update { it.copy(draft = saved?.text.orEmpty(), editingIndex = null, draftAttachments = saved?.attachments.orEmpty(), imageMode = saved?.imageMode ?: false) }
        }
        if (editing != null) {
            runTurn(onStart = consume) { onUpdate -> session.editUserMessage(editing, draft, onUpdate) }
        } else {
            runTurn(onStart = consume) { onUpdate -> session.submitUserMessage(draft, ready, onUpdate) }
        }
    }

    // ---- attachments -----------------------------------------------------------

    /** Adds picked or shared files: images are attached directly, documents are read on the computer. */
    fun addAttachments(uris: List<Uri>, deleteSource: () -> Unit = {}) {
        val importer = attachments
        val current = _state.value
        val attachmentPrivacy = current.privacy
        val remaining = (MAX_ATTACHMENTS - current.draftAttachments.size).coerceAtLeast(0)
        if (importer == null || current.busy || current.editingIndex != null || remaining == 0 || uris.isEmpty()) {
            deleteSource()
            return
        }
        if (uris.size > remaining) _state.update { it.copy(error = "You can attach up to $MAX_ATTACHMENTS files per message.") }
        for (uri in uris.take(remaining)) {
            val image = importer.isImage(uri)
            val audio = !image && importer.isAudio(uri)
            val draft = DraftAttachment(
                id = UUID.randomUUID().toString(),
                name = importer.displayName(uri),
                kind = if (image) AttachmentKind.IMAGE else AttachmentKind.DOCUMENT,
                status = DraftStatus.READING,
            )
            _state.update { it.copy(draftAttachments = it.draftAttachments + draft) }
            val job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                try {
                    val settings = _state.value.settings
                    val ephemeralId = if (attachmentPrivacy.incognito) workspace?.ephemeralSession() else null
                    val result = try {
                        runCatching {
                            if (image) {
                                importer.importImage(uri, draft.name, attachmentPrivacy.incognito, ephemeralId)
                            } else if (audio) {
                                importer.importAudio(uri, settings.searchBaseUrl, settings.searchApiKey.trim().ifEmpty { null }, attachmentPrivacy.incognito, ephemeralId)
                            } else {
                                importer.importDocument(uri, settings.searchBaseUrl, settings.searchApiKey.trim().ifEmpty { null }, attachmentPrivacy.incognito, ephemeralId)
                            }
                        }.also { result ->
                            val error = result.exceptionOrNull()
                            if (error is CancellationException) throw error
                        }
                    } finally {
                        deleteSource()
                    }
                    finishAttachment(draft.id, result)
                } finally { attachmentJobs.remove(draft.id) }
            }
            attachmentJobs[draft.id] = job
            job.start()
        }
    }

    fun removeDraftAttachment(id: String) {
        val removed = _state.value.draftAttachments.firstOrNull { it.id == id } ?: return
        attachmentJobs.remove(id)?.cancel()
        _state.update { s -> s.copy(draftAttachments = s.draftAttachments.filterNot { it.id == id }) }
        removed.attachment?.let { attachments?.delete(listOf(it)) }
    }

    /** Content shared from another app: a new chat with it attached. */
    fun receiveShared(uris: List<Uri>, text: String?) {
        if (_state.value.workspaceBusy) { _state.update { it.copy(error = "Finish the workspace operation before sharing files.") }; return }
        viewModelScope.launch {
            voice?.close()
            turnJob?.cancel()
            turnJob?.join()
            val wasPrivate = _state.value.privacy.incognito
            clearIncognito()
            resetToNewChat(preserveDraft = !wasPrivate)
            text?.takeIf { it.isNotBlank() }?.let { shared -> _state.update { it.copy(draft = shared) } }
            addAttachments(uris)
        }
    }

    /** Sends [text] directly, for suggestion chips on an empty chat. */
    fun sendSuggestion(text: String) {
        if (_state.value.busy) return
        onDraftChange(text)
        send()
    }

    private var pendingRecallQuery: String = ""

    fun retry() {
        if (_state.value.busy || !settingsReady()) return
        pendingRecallQuery = session.snapshot().filterIsInstance<Message.User>().lastOrNull()?.content.orEmpty()
        runTurn { onUpdate -> session.retry(onUpdate) }
    }

    fun regenerate() {
        if (_state.value.busy || !settingsReady()) return
        pendingRecallQuery = session.snapshot().filterIsInstance<Message.User>().lastOrNull()?.content.orEmpty()
        runTurn { onUpdate -> session.regenerate(onUpdate) }
    }

    /** Stops the reply in progress. Text received so far is kept. */
    fun stop() {
        turnJob?.cancel()
    }

    fun answerApproval(approved: Boolean) {
        approval?.complete(if (approved) ApprovalAnswer.ALLOW else ApprovalAnswer.DENY)
    }

    /** The remembered choice on cards that offer one ("Always allow"). */
    fun answerApprovalAlways() {
        approval?.complete(ApprovalAnswer.ALWAYS)
    }

    // ---- voice -----------------------------------------------------------------

    fun startCarVoice(fromCar: Boolean = true) {
        if (!_state.value.settings.androidAuto || voiceStartJob?.isActive == true) return
        if (!carVoiceSession) voice?.close()
        carVoiceSession = true
        voice?.muteMic(false)
        startVoice(fromCar)
    }

    fun stopCarVoice() { if (carVoiceSession) closeVoice() }

    fun startVoice(fromCar: Boolean = false) {
        if (voiceStartJob?.isActive == true || _state.value.workspaceBusy || !settingsReady()) return
        if (voice?.active == true) { voice.start(); holdForeground(); return }
        _state.update { it.copy(voiceError=null) }
        voiceStartJob = viewModelScope.launch {
            try {
                if (app != null) {
                    val allowed = if (fromCar) com.localfirst.assistant.phone.PermissionBroker.isGranted(app, android.Manifest.permission.RECORD_AUDIO)
                        else com.localfirst.assistant.phone.PermissionBroker.ensure(app, android.Manifest.permission.RECORD_AUDIO)
                    if (!allowed) {
                        _state.update { it.copy(voiceError="Microphone permission is needed for voice. Allow it in Android app permissions, then try again.") };return@launch
                    }
                }
                prepareLiveVoiceConversation()
                if (app != null) {
                    VoiceForegroundService.start(app, ::closeVoice)
                    if (!carVoiceSession) app?.let(VoiceBubbleService::start)
                }
                voice?.start()
                holdForeground()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app?.let(VoiceForegroundService::stop)
                _state.update { it.copy(voiceError = if (carVoiceSession) "Could not start the microphone from the car. While parked, open FRIDAY on your phone and tap Prepare car voice in Voice and server."
                    else "Voice could not start. Check microphone permission and the selected voice connection.") }
            }
        }
    }

    private suspend fun prepareLiveVoiceConversation() {
        if (_state.value.privacy.incognito) return
        turnJob?.cancel()
        turnJob?.join()
        _state.first { !it.workspaceBusy }
        // Merge the other client's latest voice history before selecting our local/offline copy.
        if (chatSync != null) runChatSync(automatic = true)?.join()
        val id = com.localfirst.assistant.voice.LiveVoiceConversation.ID
        withContext(Dispatchers.IO) {
            if (conversationStore.load(id) == null) {
                conversationStore.save(com.localfirst.assistant.voice.LiveVoiceConversation.empty(System.currentTimeMillis()))
            }
        }
        switchConversation(id)
        _state.update { it.copy(showWorkspace = false) }
    }

    fun closeVoice() { voiceStartJob?.cancel(); voiceStartJob = null; carVoiceSession = false; voice?.close(); app?.let(VoiceForegroundService::stop);app?.let(VoiceBubbleService::stop);_state.update { it.copy(voiceError=null) } }
    fun pauseVoiceFromChat() { voice?.pause("Voice paused. Resume when you're ready.") }
    fun toggleMicMute() { voice?.muteMic(voice?.state?.value?.micMuted == false) }
    fun toggleVoice() { if(voice?.active == true || voiceStartJob?.isActive == true) closeVoice() else startVoice() }

    private var dictationJob: Job? = null

    /** Speaks one message into the composer with the same speech recognition as voice mode; tap again to stop. */
    fun toggleDictation() {
        if (dictationJob?.isActive == true) { dictationJob?.cancel(); return }
        val engines = voiceEngines ?: return
        if (_state.value.busy || voice?.active == true) return
        dictationJob = viewModelScope.launch {
            _state.update { it.copy(dictating = true) }
            var io: com.localfirst.assistant.voice.VoiceIo? = null
            try {
                io = engines.select(_state.value.settings).io
                if (!io.ensureMicrophone()) { _state.update { it.copy(error = "Dictation needs microphone access.") }; return@launch }
                io.focus.acquire()
                when (val heard = io.input.listen({}, {})) {
                    is com.localfirst.assistant.voice.ListenResult.Heard ->
                        _state.update { s -> s.copy(draft = listOf(s.draft.trimEnd(), heard.text.trim()).filter(String::isNotBlank).joinToString(" ")) }
                    is com.localfirst.assistant.voice.ListenResult.Failed -> _state.update { it.copy(error = heard.message) }
                    com.localfirst.assistant.voice.ListenResult.Silence -> Unit
                }
            } finally {
                io?.focus?.release()
                _state.update { it.copy(dictating = false) }
            }
        }
    }

    /** Called when the app goes to the background, where Android blocks the mic unless the foreground service holds it. */
    fun pauseVoice() {
        val context = app
        if (VoiceForegroundService.active.value && context != null) {
            if (carVoiceSession) return
            // A foreground mic session keeps the mic: leave voice running and show the floating
            // bubble — but not over a picker (camera, files) the user just opened from the app.
            if (!attachmentPickerOpen && VoiceBubbleService.start(context)) return
        }
        if (voice?.active == true) voice.pause("Paused while the app was in the background. Tap to talk.")
    }

    fun interruptVoice() = voice?.interrupt()

    /** Opened as the phone's assistant: resume the shared live voice conversation. */
    fun startAssistantSession() {
        viewModelScope.launch {
            voice?.close()
            turnJob?.cancel()
            turnJob?.join()
            val wasPrivate = _state.value.privacy.incognito
            clearIncognito()
            if (_state.value.messages.isNotEmpty()) resetToNewChat(preserveDraft = !wasPrivate)
            startVoice()
        }
    }

    // ---- Android Auto -----------------------------------------------------------

    /** The turn in progress was asked from Android Auto, so its answer goes back to the car. */
    private var carTurn = false

    /** A message dictated in Android Auto: answered in the current chat, with the answer sent back to the car. */
    fun receiveCarMessage(text: String) {
        val context = app ?: return
        if (_state.value.pendingApproval != null) {
            val answer = VoiceReplies.approval(text)
            if (answer != null) answerApproval(answer) else CarMessaging.showReply(context, "Please reply yes or no.")
            return
        }
        viewModelScope.launch {
            if (_state.value.busy) {
                turnJob?.cancel()
                turnJob?.join()
            }
            carTurn = true
            if (!submitSpoken(text)) {
                carTurn = false
                CarMessaging.showReply(context, "I couldn't send that. Check the app on your phone.")
            }
        }
    }

    /** The answer as Android Auto should read it: plain text, short enough to listen to. */
    private fun carReply(state: ChatUiState): String {
        val lastUser = state.messages.indexOfLast { it is Message.User }
        val reply = SpeechText.fromMarkdown(
            com.localfirst.assistant.presentation.ReplyText.plain(state.messages.drop(lastUser + 1).filterIsInstance<Message.Assistant>().joinToString("\n\n") { it.content }),
        ).trim()
        return when {
            reply.isEmpty() -> state.error?.let { "Sorry, that didn't work: $it" } ?: "Sorry, I didn't get an answer."
            reply.length > CAR_REPLY_CHARS -> reply.take(CAR_REPLY_CHARS).substringBeforeLast(' ') + "… The rest is on your phone."
            else -> reply
        }
    }

    private fun submitSpoken(text: String): Boolean {
        if (_state.value.busy || _state.value.workspaceBusy || text.isBlank() || _state.value.settings.validate() != null) return false
        if (_state.value.draftAttachments.any { it.status != DraftStatus.READY }) return false
        val files = _state.value.draftAttachments.mapNotNull { it.attachment } + listOfNotNull(app?.let { ScreenContextService.snapshot(it, _state.value.privacy.incognito) })
        _state.update { it.copy(draftAttachments = emptyList(), draft = "") }
        pendingRecallQuery = text
        runTurn { onUpdate -> session.submitUserMessage(text, attachments = files, onUpdate = onUpdate) }
        return true
    }

    /**
     * Replaces the last user message with [text] and asks again, for a spoken
     * message that turned out to continue after a pause. Not when a tool already
     * ran for it, so actions never repeat.
     */
    private fun resubmitSpoken(text: String): Boolean {
        if (_state.value.busy || text.isBlank() || _state.value.settings.validate() != null) return false
        val messages = session.snapshot()
        val lastUser = messages.indexOfLast { it is Message.User }
        if (lastUser < 0 || messages.drop(lastUser + 1).any { it is Message.ToolCall }) return false
        pendingRecallQuery = text
        runTurn { onUpdate -> session.editUserMessage(lastUser, text, onUpdate) }
        return true
    }

    override fun onCleared() {
        val parked = sessionDrafts.attachments().mapNotNull { it.attachment }
        sessionDrafts.clear()
        attachmentJobs.values.toList().forEach { it.cancel() }; attachmentJobs.clear()
        discardComposer()
        attachments?.delete(parked.distinctBy { it.id })
        voice?.shutdown()
        app?.let { VoiceForegroundService.stop(it); VoiceBubbleService.stop(it); ScreenContextService.stop(it) }
        super.onCleared()
    }

    fun startEditing(index: Int) {
        val message = _state.value.messages.getOrNull(index) as? Message.User ?: return
        if (_state.value.busy) return
        if (_state.value.editingIndex == null) beforeEdit = composer(_state.value)
        _state.update { it.copy(editingIndex = index, draft = message.content, draftAttachments = emptyList()) }
    }

    fun cancelEditing() {
        val original = beforeEdit
        beforeEdit = null
        _state.update { it.copy(editingIndex = null, draft = original?.text.orEmpty(), draftAttachments = original?.attachments.orEmpty(), imageMode = original?.imageMode ?: false) }
    }

    private fun runTurn(onStart: () -> Unit = {}, block: suspend (onUpdate: (List<Message>) -> Unit) -> TurnOutcome) {
        _state.update { it.copy(turnMessagesReady = false) }
        val isFirstExchange = session.snapshot().none { it is Message.Assistant }
        val now = ZonedDateTime.now()
        session.systemPrompt = try { openingPrompt(now) }
        catch (e: Exception) { _state.update { it.copy(error = "Couldn't read saved knowledge: ${e.message}", turnMessagesReady = true) }; return }
        (provider as? com.localfirst.assistant.model.OpenAiCompatibleModelProvider)?.let {
            it.incognito = _state.value.privacy.incognito
            // Typed chats reason at the chosen level; a spoken reply can't wait for it.
            val spoken = voice?.active == true || carVoiceSession ||
                _state.value.conversationId == com.localfirst.assistant.voice.LiveVoiceConversation.ID
            it.reasoning = if (spoken) "off" else appearance().thinking.wire
        }
        session.latestUserNote = AssistantPrompts.timeNote(now)
        session.recallContext = null
        // What the user changed in the last interface reply, so the model knows ("seats = 9").
        session.snapshot().indexOfLast { it is Message.Assistant }.takeIf { it >= 0 }
            ?.let { genUiSessions.noteFor(genUiConversation, it) }
            ?.let { session.latestUserNote = "${session.latestUserNote}\n[$it]" }
        onStart()
        _state.update { it.copy(busy = true, error = null, turnMessagesReady = false) }
        holdForeground()
        phoneUse?.current?.beginTurn()
        turnJob = viewModelScope.launch {
            var outcome: TurnOutcome? = null
            var groundingAttempted = false
            try {
                val client = workspace
                if (client != null && _state.value.privacy.recall) {
                    client.memoryScope = _state.value.projectId.orEmpty()
                    try {
                        if (!_state.value.privacy.incognito) migrateLegacyMemory()
                        val recalled = JSONObject(client.request("/workspace/memory/context", "POST", JSONObject().put("query", pendingRecallQuery.take(4000)).put("scope", _state.value.projectId.orEmpty()).put("incognito", _state.value.privacy.incognito).put("current_id", _state.value.conversationId?.let { "native-" + it.replace("-", "") }.orEmpty()), timeoutMs = 8000))
                        session.recallContext = recalled.optString("context").ifEmpty { null }
                        val sources = recalled.optJSONArray("sources") ?: JSONArray()
                        _state.update { it.copy(recallSources = jsonRows(sources), recallStatus = if (sources.length() == 0) "No relevant memories needed." else "${sources.length()} relevant memory sources supplied.") }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { _state.update { it.copy(recallSources = emptyList(), recallStatus = "PC memory unavailable; this reply uses the current conversation.") } }
                }
                val grounding = com.localfirst.assistant.grounding.GroundingPrecheck
                val webTools = com.localfirst.assistant.conversation.ConversationEngine.WEB_TOOLS
                session.blockedTools = if (grounding.blocksWeb(pendingRecallQuery)) webTools else emptySet()
                // Web calls carrying private details ask first; see ConversationEngine.privateDetails.
                session.confirmedTools = emptySet()
                _state.update { it.copy(groundingResearchAvailable = grounding.largerResearch(pendingRecallQuery) && !it.privacy.incognito) }
                val searchTool = session.toolRegistry.getAvailableTools().firstOrNull { it.name == "web_search" }
                if (searchTool != null && com.localfirst.assistant.grounding.GroundingPrecheck.needsSearch(pendingRecallQuery)) {
                    groundingAttempted = true
                    _state.update { it.copy(groundingStatus = grounding.CHECKING_STATUS, groundingSources = emptyList()) }
                    val result = com.localfirst.assistant.grounding.GroundingPrecheck.run(pendingRecallQuery, searchTool)
                    if (result != null) {
                        session.latestUserNote = session.latestUserNote.orEmpty() + com.localfirst.assistant.grounding.GroundingPrecheck.note(result)
                        _state.update { it.copy(groundingStatus = grounding.retrievedStatus(result.success), groundingSources = result.sources) }
                    }
                } else _state.update { it.copy(groundingStatus = if (grounding.privateRequest(pendingRecallQuery)) grounding.PRIVATE_STATUS else null, groundingSources = emptyList()) }
                if (grounding.blocksWeb(pendingRecallQuery)) session.latestUserNote = session.latestUserNote.orEmpty() + grounding.OPT_OUT_NOTE
                // A streamed reply arrives a few tokens at a time; redrawing (and re-parsing its Markdown) for each one
                // costs CPU and battery that grow with the reply's length. The first update shows at once, the rest at
                // most every STREAM_FRAME_MS; the turn's end below writes the final messages either way.
                val frame = Any()  // Deltas can arrive on the network thread.
                var pending: List<Message>? = null
                var lastShown = 0L
                var flush: Job? = null
                outcome = block { messages ->
                    synchronized(frame) {
                        val now = System.currentTimeMillis()
                        if (now - lastShown >= STREAM_FRAME_MS && flush?.isActive != true) {
                            lastShown = now
                            _state.update { it.copy(messages = messages, turnMessagesReady = true) }
                        } else {
                            pending = messages
                            if (flush?.isActive != true) flush = viewModelScope.launch {
                                kotlinx.coroutines.delay((STREAM_FRAME_MS - (System.currentTimeMillis() - lastShown)).coerceAtLeast(0))
                                synchronized(frame) {
                                    pending?.let { latest -> lastShown = System.currentTimeMillis(); pending = null
                                        _state.update { it.copy(messages = latest, turnMessagesReady = true) } }
                                }
                            }
                        }
                    }
                }
                synchronized(frame) { flush?.cancel() }
                synchronized(frame) { pending }?.let { latest -> _state.update { it.copy(messages = latest, turnMessagesReady = true) } }
            } catch (e: CancellationException) {
                // Stopped by the user; the session already kept the partial answer.
            } catch (e: Exception) {
                _state.update { it.copy(error = e.message ?: "Something went wrong.") }
            } finally {
                val messages = session.snapshot()
                if (outcome is TurnOutcome.Completed) {
                    val userAt = messages.indexOfLast { it is Message.User }
                    val turn = messages.drop(userAt + 1)
                    if (turn.filterIsInstance<Message.ToolResult>().any { it.name == "run_on_pc" && it.success }) refreshPc(null)
                    val webResults = turn.filterIsInstance<Message.ToolResult>().filter { it.name in com.localfirst.assistant.conversation.ConversationEngine.WEB_TOOLS && it.success }
                    val sources = com.localfirst.assistant.grounding.GroundingPrecheck.mergeSources(_state.value.groundingSources + webResults.flatMap { it.sources })
                    if (groundingAttempted || webResults.isNotEmpty()) {
                        val answer = turn.filterIsInstance<Message.Assistant>().lastOrNull()?.content.orEmpty()
                        val check = com.localfirst.assistant.grounding.GroundingPrecheck.audit(answer, sources)
                        _state.update { it.copy(groundingStatus = check.status, groundingSources = sources) }
                    }
                }
                _state.update {
                    it.copy(
                        messages = messages,
                        busy = false,
                        error = (outcome as? TurnOutcome.Failed)?.error ?: it.error,
                    )
                }
                // Like Codex's turn-ended hook: drop the screen references and the banner.
                phoneUse?.current?.endTurn()
                withContext(NonCancellable) { runCatching { phoneUseDriver?.endSession() } }
                turnJob = null
                if (carTurn) {
                    carTurn = false
                    if (!_state.value.privacy.incognito) app?.let { CarMessaging.showReply(it, carReply(_state.value)) }
                }
            }
            // Save even when the user pressed Stop; this job is cancelled at that point.
            val completedSnapshot = _state.value.copy(messages = session.snapshot())
            withContext(NonCancellable) { persist() }
            if (outcome is TurnOutcome.Completed) archiveCurrentChat(completedSnapshot)
            if (isFirstExchange && outcome is TurnOutcome.Completed) generateTitle()
        }
    }

    private fun settingsReady(): Boolean {
        val error = _state.value.settings.validate() ?: return true
        _state.update { it.copy(error = error, showSettings = true, settingsError = error) }
        return false
    }

    // ---- conversations -------------------------------------------------------

    private var attachmentPickerOpen = false
    fun setAttachmentPickerOpen(open: Boolean) { attachmentPickerOpen = open }
    /** Leaving ends an incognito chat, except while a turn runs: phone use leaves FRIDAY to work in other apps. */
    fun onAppLeft() { automaticSync?.cancel(); automaticSync = null; if (_state.value.privacy.incognito && !attachmentPickerOpen && !_state.value.busy) { closeVoice(); newChat() } }

    /** The user returned to the app: the floating bubble hands control back to the inline voice panel. */
    fun onAppResumed() { app?.let(VoiceBubbleService::stop); startAutomaticSync() }
    fun startIncognito(freshSlate: Boolean = false) {
        if (_state.value.busy || _state.value.workspaceBusy) return
        viewModelScope.launch {
            turnJob?.cancel(); turnJob?.join()
            val wasPrivate = _state.value.privacy.incognito
            clearIncognito()
            resetToNewChat(preserveDraft = !wasPrivate)
            val privacy = ChatPrivacy(incognito = true, freshSlate = freshSlate)
            workspace?.incognito = true; workspace?.freshSlate = freshSlate
            app?.getSharedPreferences("brief-privacy", Context.MODE_PRIVATE)?.edit()?.putBoolean("incognito", true)?.apply()
            _state.update { it.copy(privacy = privacy, projectId = null, showWorkspace = false, imageMode = false, recallSources = emptyList(), recallStatus = null) }
            session = newSession(emptyList(), privacy)
            newPhoneUseSession()
        }
    }
    private suspend fun clearIncognito() {
        if (!_state.value.privacy.incognito) return
        discardComposer()
        attachments?.delete(session.snapshot().filterIsInstance<Message.User>().flatMap { it.attachments })
        runCatching { workspace?.endIncognito() }.onFailure { _state.update { state -> state.copy(error = "PC incognito cleanup pending; temporary files expire automatically.") } }
        app?.let { ScreenContextService.stop(it); File(it.cacheDir, "incognito").deleteRecursively() }
        app?.getSharedPreferences("brief-privacy", Context.MODE_PRIVATE)?.edit()?.putBoolean("incognito", false)?.apply()
        _state.update { it.copy(privacy = ChatPrivacy(), recallSources = emptyList(), recallStatus = null) }
    }
    fun newChat() {
        switchTo(null)
    }

    fun newProjectChat(projectId: String) { switchTo(null, projectId) }

    fun openProject(projectId: String) {
        searchHistory("")
        openWorkspace(WorkspaceDestination.PROJECT)
        _state.update { it.copy(workspaceProjectId = projectId) }
    }

    fun openConversation(id: String) {
        if (id == _state.value.conversationId) return
        switchTo(id)
    }

    fun renameConversation(id: String, title: String) {
        val clean = title.trim().take(ConversationTitles.MAX_LENGTH * 2)
        if (clean.isEmpty()) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { conversationStore.rename(id, clean) }
            if (_state.value.conversationId == id) _state.update { it.copy(title = clean) }
            refreshConversationList()
        }
    }

    fun deleteConversation(id: String) {
        viewModelScope.launch {
            if (_state.value.conversationId == id) {
                turnJob?.cancel()
                turnJob?.join()
                resetToNewChat(preserveDraft = false)
            }
            val parked = sessionDrafts.remove(id, null)
            val owned = parked?.composer?.attachments.orEmpty() + parked?.beforeEdit?.attachments.orEmpty()
            owned.forEach { attachmentJobs.remove(it.id)?.cancel() }
            attachments?.delete(owned.mapNotNull { it.attachment }.distinctBy { it.id })
            withContext(Dispatchers.IO) {
                val messages = conversationStore.load(id)?.messages.orEmpty()
                val files = messages.filterIsInstance<Message.User>().flatMap { it.attachments }
                conversationStore.delete(id)
                attachments?.delete(files)
                genUiSessions.forget(id)
                // Phone-use screenshots kept for the transcript go with the chat.
                messages.filterIsInstance<Message.ToolResult>().mapNotNull { it.image }.forEach { File(it).delete() }
            }
            refreshConversationList()
        }
    }

    private fun switchTo(id: String?, newProjectId: String? = null) {
        if (_state.value.workspaceBusy) return
        viewModelScope.launch { switchConversation(id, newProjectId) }
    }

    private suspend fun switchConversation(id: String?, newProjectId: String? = null) {
            turnJob?.cancel()
            turnJob?.join()
            val stored = if (id != null) withContext(Dispatchers.IO) { conversationStore.load(id) } else null
            if (id != null && stored == null) { refreshConversationList(); return }
            parkDraft()
            clearIncognito()
            if (stored == null) {
                resetToNewChat(preserveDraft = false)
                _state.update { it.copy(projectId = newProjectId, showWorkspace = false) }
                restoreDraft(null, newProjectId)
                return
            }
            session = newSession(stored.messages)
            newPhoneUseSession()
            createdAt = stored.summary.createdAt
            _state.update { it.copy(conversationId = id, imageMode = false, projectId = stored.summary.projectId,
                title = stored.summary.title, messages = stored.messages, draft = "", editingIndex = null, error = null) }
            restoreDraft(id, stored.summary.projectId)
    }

    private fun clearDraftAttachments() {
        val old = _state.value.draftAttachments.mapNotNull { it.attachment }
        _state.update { it.copy(draftAttachments = emptyList()) }
        attachments?.delete(old)
    }

    private fun resetToNewChat(preserveDraft: Boolean = true) {
        if (preserveDraft) parkDraft() else discardComposer()
        closePcScreen()
        _state.update { it.copy(pcSessionId=null,pcSession=null) }
        clearDraftAttachments()
        session = newSession(emptyList())
        newPhoneUseSession()
        genUiSessions.forget("draft")
        genUiSessions.forget("incognito")
        _state.update {
            it.copy(
                conversationId = null,
                groundingStatus = null, groundingSources = emptyList(), groundingResearchAvailable = false,
                title = ConversationTitles.NEW_CHAT,
                messages = emptyList(),
                draft = "",
                editingIndex = null,
                error = null,
                voiceError = null,
                draftAttachments = emptyList(),
            )
        }
    }

    private suspend fun persist() = _state.value.privacy.checkpoint { persistNormal() }

    private suspend fun persistNormal() {
        val messages = session.snapshot()
        if (messages.isEmpty()) return
        val now = clock()
        val current = _state.value
        val id = current.conversationId ?: UUID.randomUUID().toString().also { createdAt = now }
        val title = if (current.conversationId == null) {
            ConversationTitles.fromFirstMessage(messages.first { it is Message.User } as Message.User)
        } else {
            current.title
        }
        val summary = ConversationSummary(id = id, title = title, createdAt = createdAt, updatedAt = now, projectId = current.projectId)
        withContext(Dispatchers.IO) { conversationStore.save(StoredConversation(summary, messages)) }
        if (current.conversationId == null) genUiSessions.rename("draft", id)
        _state.update { if (it.conversationId == null || it.conversationId == id) it.copy(conversationId = id, title = title) else it }
        refreshConversationList()
    }

    private suspend fun generateTitle() {
        if (!_state.value.privacy.persist) return
        val id = _state.value.conversationId ?: return
        if (id == com.localfirst.assistant.voice.LiveVoiceConversation.ID) return
        val messages = session.snapshot()
        val firstUser = messages.firstOrNull { it is Message.User } as? Message.User ?: return
        val firstAnswer = messages.firstOrNull { it is Message.Assistant && it.content.isNotBlank() } as? Message.Assistant
        val title = ConversationTitles.generate(provider, firstUser.content, firstAnswer?.content.orEmpty()) ?: return
        withContext(Dispatchers.IO) { conversationStore.rename(id, title) }
        if (_state.value.conversationId == id) _state.update { it.copy(title = title) }
        refreshConversationList()
    }

    private fun refreshConversationList() {
        viewModelScope.launch {
            val query = _state.value.historyQuery
            val list = withContext(Dispatchers.IO) {
                if (query.isBlank()) conversationStore.list() else conversationStore.search(query).map { it.first }
            }
            if (_state.value.historyQuery != query) return@launch
            _state.update { it.copy(conversations = list) }
        }
    }

    /** The system prompt a turn starts from (before recalled memories), shared with [primeOpening] so they always match. */
    private fun openingPrompt(now: ZonedDateTime): String =
        AssistantPrompts.system(now, interactiveAnswers = appearance().interactiveAnswers) +
            com.localfirst.assistant.voice.LiveVoiceConversation.instructions(_state.value.conversationId, _state.value.privacy.incognito) +
            (if (_state.value.privacy.freshSlate) "" else knowledgeStore?.context(_state.value.projectId, includeMemories = workspace == null).orEmpty())

    private var primeJob: Job? = null

    /**
     * Sends a new chat's opening (system prompt and tools) to the PC ahead of the first message, so it
     * can prepare its snapshot while you're still typing. The PC ignores openings it already has.
     */
    fun primeOpening() {
        if (workspace == null || _state.value.privacy.incognito || _state.value.messages.isNotEmpty() || primeJob?.isActive == true) return
        primeJob = viewModelScope.launch {
            runCatching {
                val opening = newSession(emptyList())
                opening.systemPrompt = openingPrompt(ZonedDateTime.now())
                opening.primeOpening()
            }
        }
    }

    private fun newSession(messages: List<Message>, privacy: ChatPrivacy = ChatPrivacy()) = ConversationSession(
        modelProvider = provider,
        toolRegistry = if (!privacy.incognito) toolRegistry else ToolRegistry().apply { toolRegistry.getAvailableTools().filter { privacy.allowsTool(it.name) }.forEach(::register) },
        systemPrompt = AssistantPrompts.system(ZonedDateTime.now()),
        initialMessages = messages,
        confirmer = confirmer,
        checkpoint = { persist() },
    ).also { session ->
        session.contextManaged = contextManaged
        session.capturePhoneScreen = {
            app?.let { ScreenContextService.captureFreshSnapshot(it, privacy.incognito) }
        }
    }

    /** Reads whether the server bounds the context itself, so chat history need not be pre-trimmed. */
    private fun refreshContextCapability(client: WorkspaceClient) {
        viewModelScope.launch(Dispatchers.IO) {
            val managed = runCatching { JSONObject(client.request("/health")) }
                .getOrNull()?.optBoolean("context_managed", false) ?: false
            contextManaged = managed
            session.contextManaged = managed
        }
    }

    private fun parseLocalModelStatus(obj: JSONObject) {
        val arr = obj.optJSONArray("models") ?: return
        val list = buildList {
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                val id = row.optString("id").trim()
                if (id.isNotEmpty()) {
                    add(com.localfirst.assistant.client.LocalModel(
                        id = id,
                        label = row.optString("label").ifBlank { id },
                        shortLabel = row.optString("short_label").ifBlank { row.optString("label").ifBlank { id } },
                        active = row.optBoolean("active", false),
                        switching = row.optBoolean("switching", false),
                    ))
                }
            }
        }
        fun optNonNull(key: String): String? =
            if (obj.isNull(key)) null else obj.optString(key).takeIf { it.isNotBlank() && it != "null" }
        val active = optNonNull("active")
        val switching = optNonNull("switching_to")
        val err = optNonNull("error")
        _state.update {
            it.copy(
                localModels = list,
                activeLocalModel = active ?: it.activeLocalModel,
                switchingModel = switching,
                error = err ?: it.error,
            )
        }
    }

    private fun refreshLocalModels(client: WorkspaceClient) {
        viewModelScope.launch(Dispatchers.IO) {
            val obj = runCatching { JSONObject(client.request("/workspace/models")) }.getOrNull() ?: return@launch
            parseLocalModelStatus(obj)
            val switching = _state.value.switchingModel
            if (switching != null) {
                pollModelSwitch(client, switching)
            } else {
                val active = _state.value.activeLocalModel
                if (active != null && _state.value.error == null) syncActiveLocalModel(client, active)
            }
        }
    }

    private suspend fun syncActiveLocalModel(client: WorkspaceClient, active: String) {
        val current = settingsStore.load()
        if (current.model != active) {
            val updated = current.copy(model = active)
            settingsStore.save(updated)
            withContext(Dispatchers.Main) {
                provider = providers(updated)
                session = newSession(_state.value.messages, _state.value.privacy)
                _state.update { it.copy(settings = updated) }
                onSettingsSaved(updated)
            }
        }
        refreshContextCapability(client)
    }

    private fun pollModelSwitch(client: WorkspaceClient, targetId: String) {
        modelSwitchJob?.cancel()
        modelSwitchJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                var consecutiveFailures = 0
                while (_state.value.switchingModel != null) {
                    delay(2500)
                    val poll = runCatching { JSONObject(client.request("/workspace/models")) }.getOrNull()
                    if (poll == null) {
                        consecutiveFailures++
                        if (consecutiveFailures >= 15) {
                            _state.update { it.copy(switchingModel = null, error = "Lost connection while switching model. Refresh to check status.") }
                            return@launch
                        }
                        continue
                    }
                    consecutiveFailures = 0
                    parseLocalModelStatus(poll)
                }
                val active = _state.value.activeLocalModel ?: targetId
                if (_state.value.error == null) syncActiveLocalModel(client, active)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(switchingModel = null, error = e.message ?: "Could not switch model") }
            }
        }
    }

    private var modelSwitchJob: Job? = null
    fun selectLocalModel(id: String) {
        val client = workspace ?: return
        if (id == _state.value.activeLocalModel && _state.value.switchingModel == null) return
        modelSwitchJob?.cancel()
        modelSwitchJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                _state.update { it.copy(switchingModel = id, error = null) }
                val res = JSONObject(client.request("/workspace/models/select", "POST", JSONObject().put("model", id)))
                parseLocalModelStatus(res)
                var consecutiveFailures = 0
                while (_state.value.switchingModel != null) {
                    delay(2500)
                    val poll = runCatching { JSONObject(client.request("/workspace/models")) }.getOrNull()
                    if (poll == null) {
                        consecutiveFailures++
                        if (consecutiveFailures >= 15) {
                            _state.update { it.copy(switchingModel = null, error = "Lost connection while switching model. Refresh to check status.") }
                            return@launch
                        }
                        continue
                    }
                    consecutiveFailures = 0
                    parseLocalModelStatus(poll)
                }
                val active = _state.value.activeLocalModel ?: id
                if (_state.value.error == null) syncActiveLocalModel(client, active)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(switchingModel = null, error = e.message ?: "Could not switch model") }
            }
        }
    }

    fun searchHistory(query: String) { _state.update { it.copy(historyQuery = query) }; refreshConversationList() }

    fun openWorkspace(destination: WorkspaceDestination = WorkspaceDestination.SETTINGS) {
        if (destination == WorkspaceDestination.PROJECTS) searchHistory("")
        _state.update { it.copy(showWorkspace = true, workspaceDestination = destination, knowledge = runCatching { knowledgeStore?.load() }.getOrNull() ?: Knowledge()) }
        when (destination) { WorkspaceDestination.ACTIVITY -> refreshAgentActivity(); WorkspaceDestination.ACCOUNTS -> refreshAccounts(); else -> refreshWorkspace() }
        if (destination in listOf(WorkspaceDestination.MEMORY, WorkspaceDestination.IMPORT_CHATGPT, WorkspaceDestination.MEMORY_REVIEW, WorkspaceDestination.MEMORY_ARCHIVE)) refreshMemory()
    }
    fun dismissWorkspace() { closePcScreen();_state.update { it.copy(showWorkspace = false) } }

    private suspend fun loadAgentActivity(taskId: String? = null, after: Long? = null) {
        val client = workspace ?: error("Computer unavailable.")
        val health = JSONObject(client.request("/workspace/agent/health"))
        val tasks = JSONArray(client.request("/workspace/agent/tasks"))
        val task = taskId?.let { JSONObject(client.request("/workspace/agent/tasks/$it")) }
        val cursor = after ?: if (_state.value.agentTask?.optString("id") == taskId) _state.value.agentEventAfter else 0L
        val events = taskId?.let { JSONArray(client.request("/workspace/agent/tasks/$it/events?limit=200&after=$cursor")) }
        _state.update { it.copy(
            agentReady = health.optBoolean("ready"), agentDetail = health.optString("detail"),
            agentOutgoingReady = health.optBoolean("outgoing_ready"),
            agentOutgoingBusy = health.optInt("active_outgoing") > 0,
            agentTasks = (0 until tasks.length()).map { tasks.getJSONObject(it) },
            agentTask = task, agentEventAfter = cursor, agentEvents = events?.let { e -> (0 until e.length()).map { e.getJSONObject(it) } }.orEmpty(),
        ) }
    }
    fun refreshAgentActivity(taskId: String? = null, after: Long? = null) = workspaceAction(allowDuringChat = true) {
        loadAgentActivity(taskId, after)
        if (taskId == null) loadAccounts()
        "Activity updated."
    }
    private suspend fun loadAccounts() {
        val client = workspace ?: error("Computer unavailable.")
        val accounts = JSONObject(client.request("/workspace/agent/accounts")).getJSONArray("accounts")
        val providers = JSONArray(client.request("/workspace/agent/accounts/providers"))
        _state.update { it.copy(connectedAccounts = (0 until accounts.length()).map { index -> accounts.getJSONObject(index) },
            accountProviders = (0 until providers.length()).map { index -> providers.getJSONObject(index) }) }
    }
    private suspend fun loadBrief() {
        val client = workspace ?: error("Computer unavailable.")
        val prefs = JSONObject(client.request("/workspace/agent/briefing/settings"))
        app?.let { com.localfirst.assistant.voice.WakeQuietHours.save(it, prefs.optString("quiet_start"), prefs.optString("quiet_end")) }
        val scope = Uri.encode(_state.value.projectId.orEmpty())
        val followups = JSONArray(client.request("/workspace/agent/briefing/followups?scope=$scope"))
        val proposals = JSONObject(client.request("/workspace/agent/briefing/proposals?scope=$scope"))
        val accounts = JSONObject(client.request("/workspace/agent/accounts")).getJSONArray("accounts")
        _state.update { it.copy(dailyBrief = if (it.briefPreferences?.optString("revision") == prefs.optString("revision")) it.dailyBrief else null, briefPreferences = prefs, briefFollowups = jsonRows(followups), briefProposals = jsonRows(proposals.getJSONArray("items")), connectedAccounts = jsonRows(accounts)) }
    }
    fun refreshBrief() = workspaceAction { loadBrief(); "" }
    fun refreshDashboard() {
        val current=_state.value
        if(current.privacy.incognito||current.dashboard.loading&&current.dashboard.scope==current.projectId.orEmpty())return
        val selectedScope=current.projectId.orEmpty()
        dashboardJob?.cancel()
        val generation=++dashboardGeneration
        _state.update { it.copy(dashboard=DashboardState(scope=selectedScope,loading=true)) }
        dashboardJob=viewModelScope.launch {
            try {
                val data=withContext(Dispatchers.IO) {
                    val client=workspace?:error("Computer unavailable")
                    val snapshot=JSONObject(client.request("/workspace/agent/briefing/build","POST",JSONObject().put("scope",selectedScope)))
                    val scope=Uri.encode(selectedScope)
                    val followups=jsonRows(JSONArray(client.request("/workspace/agent/briefing/followups?scope=$scope")))
                    val proposals=jsonRows(JSONObject(client.request("/workspace/agent/briefing/proposals?scope=$scope")).getJSONArray("items"))
                    val jobs=JSONArray(client.request("/workspace/jobs"))
                    val agentTasks=jsonRows(JSONArray(client.request("/workspace/agent/tasks?limit=100")))
                    val goals=runCatching { jsonRows(JSONObject(client.request("/workspace/agent/proactive/goals?scope=$scope")).getJSONArray("items")) }.getOrDefault(emptyList())
                    val nudgesObj=runCatching { JSONObject(client.request("/workspace/agent/proactive/nudges")) }.getOrNull()
                    val nudges=nudgesObj?.optJSONArray("items")?.let(::jsonRows).orEmpty()
                    val signals=nudgesObj?.optJSONObject("signals")
                    DashboardState(scope=selectedScope,loaded=true,snapshot=snapshot,followups=followups,proposals=proposals,tasks=(0 until jobs.length()).map { BackgroundTask.from(jobs.getJSONObject(it)) },agentTasks=agentTasks,goals=goals,nudges=nudges,signals=signals)
                }
                // No calendar connected on the PC: show today from the phone's own calendar instead.
                val pcCalendar=data.snapshot?.optJSONArray("sections")?.let { s -> (0 until s.length()).map { s.getJSONObject(it) } }?.firstOrNull { it.optString("kind")=="calendar" }
                val withPhone=if(pcCalendar?.optString("status")=="available") data else phoneCalendarToday(data)
                if(generation==dashboardGeneration)_state.update { if(!it.privacy.incognito&&it.projectId.orEmpty()==selectedScope)it.copy(dashboard=withPhone) else it.copy(dashboard=DashboardState(scope=it.projectId.orEmpty())) }
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) { if(generation==dashboardGeneration)_state.update { if(!it.privacy.incognito&&it.projectId.orEmpty()==selectedScope)it.copy(dashboard=DashboardState(scope=selectedScope,error="Your sources could not be refreshed. Check the computer connection and selected account permissions."))else it.copy(dashboard=DashboardState(scope=it.projectId.orEmpty())) } }
        }
    }
    private var askedForCalendar=false

    /** Today's events from the phone's calendar. Asks for permission once; after that, waits for the user to tap. */
    private suspend fun phoneCalendarToday(data:DashboardState):DashboardState {
        val context=app?:return data
        val granted=com.localfirst.assistant.phone.PermissionBroker.isGranted(context,android.Manifest.permission.READ_CALENDAR)
        if(!granted&&askedForCalendar)return data.copy(phoneCalendarNeedsPermission=true)
        askedForCalendar=true
        return try {
            val today=java.time.LocalDate.now().atStartOfDay()
            data.copy(phoneEvents=com.localfirst.assistant.phone.AndroidPhoneActions(context).upcomingEvents(today,today.plusDays(1)))
        } catch(e:CancellationException) { throw e }
        catch(e:Exception) { data.copy(phoneCalendarNeedsPermission=true) }
    }

    /** From the dashboard: ask for calendar access, then show today's events. */
    fun allowPhoneCalendar() {
        val context=app?:return
        viewModelScope.launch {
            if(com.localfirst.assistant.phone.PermissionBroker.ensure(context,android.Manifest.permission.READ_CALENDAR))refreshDashboard()
        }
    }

    /** Opens the phone's calendar app at [at], or now. */
    fun openPhoneCalendar(at:java.time.LocalDateTime?=null) {
        val context=app?:return
        runCatching {
            val millis=at?.atZone(java.time.ZoneId.systemDefault())?.toInstant()?.toEpochMilli()?:System.currentTimeMillis()
            val uri=android.content.ContentUris.withAppendedId(android.provider.CalendarContract.CONTENT_URI.buildUpon().appendPath("time").build(),millis)
            context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,uri).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    fun clearDashboard() { ++dashboardGeneration;dashboardJob?.cancel();dashboardJob=null;_state.update { it.copy(dashboard=DashboardState(scope=it.projectId.orEmpty())) } }
    fun completeDashboardFollowup(id:String) = changeFollowup(id)
    fun dismissDashboardProposal(id:String) = workspaceAction {
        workspace?.request("/workspace/agent/briefing/proposals/$id/dismiss","POST")?:error("Computer unavailable")
        _state.update { it.copy(dashboard=it.dashboard.copy(proposals=it.dashboard.proposals.filterNot { row->row.optString("id")==id })) };"Suggestion dismissed."
    }
    fun addProactiveGoal(title:String, description:String="", kind:String="general", checkQuery:String="", cadenceMinutes:Int=240, scope:String=_state.value.projectId.orEmpty()) = workspaceAction {
        val client = workspace ?: error("Computer unavailable")
        client.request("/workspace/agent/proactive/goals", "POST", JSONObject()
            .put("title", title.trim()).put("description", description.trim()).put("kind", kind)
            .put("check_query", checkQuery.trim()).put("cadence_minutes", cadenceMinutes).put("scope", scope))
        val goals = jsonRows(JSONObject(client.request("/workspace/agent/proactive/goals?scope=${Uri.encode(scope)}")).getJSONArray("items"))
        _state.update { it.copy(dashboard = it.dashboard.copy(goals = goals)) }
        "Goal saved."
    }
    fun setProactiveGoalStatus(id:String, status:String, scope:String=_state.value.projectId.orEmpty()) = workspaceAction {
        val client = workspace ?: error("Computer unavailable")
        client.request("/workspace/agent/proactive/goals/$id", "PATCH", JSONObject().put("status", status))
        val goals = jsonRows(JSONObject(client.request("/workspace/agent/proactive/goals?scope=${Uri.encode(scope)}")).getJSONArray("items"))
        _state.update { it.copy(dashboard = it.dashboard.copy(goals = goals)) }
        ""
    }
    fun deleteProactiveGoal(id:String) = workspaceAction {
        val client = workspace ?: error("Computer unavailable")
        client.request("/workspace/agent/proactive/goals/$id", "DELETE")
        _state.update { it.copy(dashboard = it.dashboard.copy(goals = it.dashboard.goals.filterNot { row -> row.optString("id") == id })) }
        "Goal removed."
    }
    fun evaluateProactive(scope:String=_state.value.projectId.orEmpty()) = workspaceAction {
        val client = workspace ?: error("Computer unavailable")
        val res = JSONObject(client.request("/workspace/agent/proactive/evaluate", "POST", JSONObject().put("scope", scope).put("force", true)))
        val nudges = jsonRows(res.optJSONArray("items") ?: JSONArray())
        _state.update { it.copy(dashboard = it.dashboard.copy(nudges = nudges)) }
        "Checked proactive signals."
    }
    fun approveProactiveNudge(id:String, onApproved:(JSONObject)->Unit={}) = workspaceAction {
        val client = workspace ?: error("Computer unavailable")
        val res = JSONObject(client.request("/workspace/agent/proactive/nudges/$id/approve", "POST"))
        _state.update { it.copy(dashboard = it.dashboard.copy(nudges = it.dashboard.nudges.filterNot { row -> row.optString("id") == id })) }
        res.optJSONObject("nudge")?.let { nudge -> withContext(Dispatchers.Main) { onApproved(nudge) } }
        ""
    }
    fun snoozeProactiveNudge(id:String, hours:Int=2) = workspaceAction {
        val client = workspace ?: error("Computer unavailable")
        client.request("/workspace/agent/proactive/nudges/$id/snooze", "POST", JSONObject().put("hours", hours))
        _state.update { it.copy(dashboard = it.dashboard.copy(nudges = it.dashboard.nudges.filterNot { row -> row.optString("id") == id })) }
        "Snoozed for ${hours}h."
    }
    fun dismissProactiveNudge(id:String) = workspaceAction {
        val client = workspace ?: error("Computer unavailable")
        client.request("/workspace/agent/proactive/nudges/$id/dismiss", "POST")
        _state.update { it.copy(dashboard = it.dashboard.copy(nudges = it.dashboard.nudges.filterNot { row -> row.optString("id") == id })) }
        "Dismissed."
    }
    fun updateProactiveSignals(signals: JSONObject) = workspaceAction {
        val client = workspace ?: error("Computer unavailable")
        val saved = JSONObject(client.request("/workspace/agent/proactive/signals", "PUT", signals))
        _state.update { it.copy(dashboard = it.dashboard.copy(signals = saved)) }
        ""
    }
    fun saveBriefPreferences(preferences: JSONObject) = workspaceAction {
        workspace?.request("/workspace/agent/briefing/settings", "PUT", preferences) ?: error("Computer unavailable.")
        _state.update { it.copy(dailyBrief = null) }
        if (preferences.optBoolean("morning_enabled") || preferences.optBoolean("proactive_enabled")) app?.let {
            if (android.os.Build.VERSION.SDK_INT >= 33) withContext(Dispatchers.Main) { com.localfirst.assistant.phone.PermissionBroker.ensure(it, android.Manifest.permission.POST_NOTIFICATIONS) }
            TaskNotifications.enable(it)
        }
        loadBrief(); ""
    }
    fun buildDailyBrief() = workspaceAction {
        _state.update { it.copy(dailyBrief = null) }
        val snapshot = JSONObject(workspace?.request("/workspace/agent/briefing/build", "POST", JSONObject().put("scope", _state.value.projectId.orEmpty())) ?: error("Computer unavailable."))
        _state.update { it.copy(dailyBrief = snapshot) }; "Today's source snapshot checked. No model inference or outgoing action."
    }
    fun findWeatherCity(query: String) = workspaceAction {
        _state.update { it.copy(weatherLocations = emptyList()) }
        val result = JSONObject(workspace?.request("/workspace/agent/briefing/locations", "POST", JSONObject().put("query", query)) ?: error("Computer unavailable."))
        _state.update { it.copy(weatherLocations = jsonRows(result.getJSONArray("locations"))) }; "Select your intended weather city."
    }
    fun addFollowup(title: String, due: String?) = workspaceAction {
        workspace?.request("/workspace/agent/briefing/followups", "POST", JSONObject().put("title", title.trim()).put("scope", _state.value.projectId.orEmpty()).put("due", due ?: JSONObject.NULL)) ?: error("Computer unavailable.")
        syncFollowups(); "Follow-up saved."
    }
    fun changeFollowup(id: String, delete: Boolean = false) = workspaceAction {
        workspace?.request("/workspace/agent/briefing/followups/$id", if (delete) "DELETE" else "PATCH", if (delete) null else JSONObject().put("status", "done")) ?: error("Computer unavailable.")
        syncFollowups(); if (delete) "Follow-up deleted." else "Follow-up marked done."
    }
    /** Moves a follow-up to [due] (an ISO time with offset): snooze or reschedule. */
    fun snoozeFollowup(id: String, due: String) = workspaceAction {
        workspace?.request("/workspace/agent/briefing/followups/$id", "PATCH", JSONObject().put("status", "open").put("due", due)) ?: error("Computer unavailable.")
        syncFollowups(); "Follow-up moved."
    }
    /** Refreshes open follow-ups for both the dashboard and the brief settings. */
    private suspend fun syncFollowups() {
        val client = workspace ?: error("Computer unavailable.")
        val scope = Uri.encode(_state.value.projectId.orEmpty())
        val followups = jsonRows(JSONArray(client.request("/workspace/agent/briefing/followups?scope=$scope")))
        val proposals = runCatching { jsonRows(JSONObject(client.request("/workspace/agent/briefing/proposals?scope=$scope")).getJSONArray("items")) }.getOrNull()
        _state.update { it.copy(briefFollowups = followups, briefProposals = proposals ?: it.briefProposals,
            dashboard = if (it.dashboard.loaded) it.dashboard.copy(followups = followups, proposals = proposals ?: it.dashboard.proposals) else it.dashboard) }
    }
    fun refreshCheckins() = workspaceAction {
        workspace?.request("/workspace/agent/briefing/proposals/refresh", "POST", JSONObject().put("scope", _state.value.projectId.orEmpty())) ?: error("Computer unavailable.")
        loadBrief(); "Eligible proposals checked; no account reads or inference."
    }
    fun dismissCheckin(id: String) = workspaceAction {
        workspace?.request("/workspace/agent/briefing/proposals/$id/dismiss", "POST") ?: error("Computer unavailable.")
        syncFollowups(); "Proposal dismissed."
    }
    fun discussDailyBrief() = chatAbout("Help me plan my day. Check my calendar and daily brief for today, then tell me what to prioritize.")

    /** Starts a deep-research task from the draft: a fixed multi-step plan, approved in Activity, reported back for discussion. */
    fun proposeDeepResearch() {
        if (_state.value.busy || _state.value.workspaceBusy || _state.value.privacy.incognito) return
        val (prompt, plan) = com.localfirst.assistant.client.DeepResearch.proposal(_state.value.draft)
            .getOrElse { e -> if (_state.value.draft.isNotBlank()) _state.update { it.copy(error = e.message) }; return }
        proposeAgentTask(prompt, plan)
        _state.update { it.copy(showWorkspace = true, workspaceDestination = WorkspaceDestination.ACTIVITY) }
    }

    /** Copies this chat from [index] (a user message) into a new branch and opens it. */
    fun branchFrom(index: Int) {
        val current = _state.value
        if (current.busy || current.workspaceBusy || !current.privacy.persist) return
        val prefix = current.messages.take(index + 1)
        if (prefix.isEmpty() || prefix.last() !is Message.User) return
        viewModelScope.launch {
            turnJob?.cancel()
            turnJob?.join()
            val id = UUID.randomUUID().toString()
            val now = clock()
            withContext(Dispatchers.IO) {
                conversationStore.save(StoredConversation(
                    ConversationSummary(id, current.title + " (branch)", now, now, current.projectId), prefix))
            }
            refreshConversationList()
            switchTo(id)
        }
    }

    /** Saves this chat as a Markdown file on the computer and opens it. */
    fun exportChat() {
        val current = _state.value
        if (current.messages.isEmpty() || current.workspaceBusy || current.privacy.incognito) return
        workspaceAction {
            val name = (current.title.ifBlank { "Chat" }.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifBlank { "Chat" }.take(80) + ".md")
            val result = workspace?.request("/workspace/create-file", "POST",
                JSONObject().put("name", name).put("content", com.localfirst.assistant.presentation.ChatExport.markdown(current.title, current.messages)))
                ?: error("Computer unavailable.")
            val uri = runCatching { JSONObject(result).optString("url").takeIf { it.isNotBlank() } }.getOrNull()
            if (uri != null) workspace?.openArtifact(uri)
            "Chat exported to $name."
        }
    }

    /** Shares [text] through Android's share sheet. */
    fun shareText(text: String) {
        val context = app ?: return
        val trimmed = text.trim().take(20000)
        if (trimmed.isEmpty()) return
        context.startActivity(android.content.Intent.createChooser(
            android.content.Intent(android.content.Intent.ACTION_SEND).putExtra(android.content.Intent.EXTRA_TEXT, trimmed).setType("text/plain"),
            "Share").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Opens an answer in the canvas editor. */
    fun openCanvas(text: String) {
        if (_state.value.busy) return
        val doc = CanvasDoc.from(_state.value.title, text) ?: return
        _state.update { it.copy(canvas = doc) }
    }

    fun updateCanvas(title: String, body: String) {
        _state.update { it.copy(canvas = it.canvas?.copy(title = title.take(80), body = body)) }
    }

    fun closeCanvas() { _state.update { it.copy(canvas = null) } }

    /** Saves the canvas document as a Markdown file on the computer. */
    fun saveCanvas() {
        val doc = _state.value.canvas ?: return
        if (doc.body.isBlank() || _state.value.workspaceBusy || _state.value.privacy.incognito) return
        workspaceAction {
            val name = (doc.title.ifBlank { "Draft" }.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifBlank { "Draft" }.take(80) + ".md")
            workspace?.request("/workspace/artifacts", "POST", JSONObject().put("request", java.util.UUID.randomUUID().toString()).put("title", doc.title).put("project", _state.value.projectId.orEmpty()).put("source", _state.value.conversationId?.let { "chat:$it" }.orEmpty()).put("kind", doc.kind).apply { if (doc.kind == "app") put("content", JSONObject().put("version", 1).put("format", "genui").put("source", doc.body)) else put("text", doc.body) })
                ?: error("Computer unavailable.")
            _state.update { it.copy(canvas = if (it.canvas == doc) null else it.canvas) }
            "Draft saved as an editable artifact in Library."
        }
    }

    /** Remembers answer feedback as a lesson for future chats. Tapping is the explicit ask. */
    fun saveAnswerFeedback(question: String, answer: String, liked: Boolean) {
        if (_state.value.workspaceBusy || _state.value.privacy.incognito) return
        val text = ((if (liked) "User liked this answer; reuse the style. " else "User disliked this answer; avoid this style. ") +
            "Q: ${question.trim().take(300)} A: ${com.localfirst.assistant.presentation.ReplyText.plain(answer).trim().take(500)}").take(900)
        workspaceAction {
            val client = workspace ?: error("PC memory unavailable.")
            val query = Uri.encode(question.trim().take(100).ifBlank { text.take(100) })
            val existing = runCatching {
                JSONArray(client.request("/workspace/memory/memories?q=$query&offset=0&limit=200"))
            }.getOrNull()
            val duplicate = existing?.let { rows -> (0 until rows.length()).any { rows.optJSONObject(it)?.optString("text") == text } } == true
            if (duplicate) return@workspaceAction "Already noted — no duplicate saved."
            client.request("/workspace/memory/memories", "POST", JSONObject().put("text", text)
                .put("category", "preference").put("scope", _state.value.projectId.orEmpty()).put("pinned", true))
            if (liked) "Noted — I'll reuse what worked." else "Noted — I'll avoid that style."
        }
    }

    /** Starts a new chat in the current project and sends [text]: the dashboard's quick actions. */
    fun chatAbout(text: String) {
        val message = text.trim().take(4000)
        if (message.isEmpty() || _state.value.busy || _state.value.privacy.incognito) return
        viewModelScope.launch {
            turnJob?.cancel()
            turnJob?.join()
            resetToNewChat()
            _state.update { it.copy(showWorkspace = false, imageMode = false, draft = message) }
            send()
        }
    }

    fun refreshAccounts() {
        viewModelScope.launch {
            repeat(100) { if (!_state.value.workspaceBusy) { workspaceAction(allowDuringChat = true) { loadAccounts(); "Accounts updated." }; return@launch }; delay(100) }
        }
    }
    fun configureAccountProvider(provider: String, clientId: String, clientSecret: String?) = workspaceAction {
        val body = JSONObject().put("client_id", clientId.trim()).apply { clientSecret?.takeIf(String::isNotBlank)?.let { put("client_secret", it) } }
        workspace?.request("/workspace/agent/accounts/config/$provider", "POST", body) ?: error("Computer unavailable.")
        loadAccounts(); "Provider configured on the PC."
    }
    fun connectMailAccount(email: String, username: String, password: String, imapHost: String, smtpHost: String, smtpPort: Int) = workspaceAction {
        val body = JSONObject().put("email", email.trim()).put("username", username.trim()).put("password", password).put("imap_host", imapHost.trim())
        if (smtpHost.isNotBlank()) { body.put("smtp_host", smtpHost.trim()); body.put("smtp_port", smtpPort) }
        workspace?.request("/workspace/agent/accounts/imap", "POST", body) ?: error("Computer unavailable.")
        loadAccounts(); "Mail account connected. SMTP settings are saved; sending remains disabled."
    }
    fun beginAccountSignIn(provider: String, features: List<String>) = workspaceAction {
        val value = JSONObject(workspace?.request("/workspace/agent/accounts/oauth/start", "POST", JSONObject().put("provider", provider).put("features", JSONArray(features))) ?: error("Computer unavailable."))
        _state.update { it.copy(oauthFlow = value, oauthLaunched = false, oauthCompleting = false, oauthResolutionFlow = null) }; "Continue in the provider’s sign-in screen."
    }
    fun consumeAccountLaunch(id: String): Boolean {
        if (_state.value.oauthLaunched || _state.value.privacy.incognito || _state.value.oauthFlow?.optString("flow_id") != id) return false
        _state.update { it.copy(oauthLaunched = true) }; return true
    }
    fun activeAccountFlow(id: String?): Boolean = id != null && !_state.value.privacy.incognito && _state.value.oauthFlow?.optString("flow_id") == id
    fun markAccountResolution(id: String) { if (activeAccountFlow(id)) _state.update { it.copy(oauthResolutionFlow = id) } }
    fun googleAccountResult(code: String?) {
        val expected = _state.value.oauthResolutionFlow
        if (!activeAccountFlow(expected)) return
        if (code.isNullOrBlank()) failAccountSignIn() else finishAccountSignIn(code, expectedFlowId = expected)
    }
    fun finishAccountSignIn(code: String, returnedState: String? = null, expectedFlowId: String? = null) {
        val flow = _state.value.oauthFlow ?: return
        if (expectedFlowId != null && flow.optString("flow_id") != expectedFlowId) return
        if (_state.value.privacy.incognito || (returnedState != null && returnedState != flow.optString("state"))) { failAccountSignIn("Sign-in state did not match; start again."); return }
        if (_state.value.oauthCompleting) return
        _state.update { it.copy(oauthCompleting = true) }
        viewModelScope.launch {
            repeat(300) {
                if (_state.value.oauthFlow?.optString("flow_id") != flow.optString("flow_id")) return@launch
                if (_state.value.privacy.incognito) { failAccountSignIn("Leave incognito before connecting accounts."); return@launch }
                if (!_state.value.workspaceBusy && !_state.value.busy) {
                    _state.update { it.copy(oauthFlow = null, oauthLaunched = false, oauthCompleting = false, oauthResolutionFlow = null) }
                    workspaceAction {
            workspace?.request("/workspace/agent/accounts/oauth/complete", "POST", JSONObject().put("flow_id", flow.getString("flow_id")).put("state", flow.getString("state")).put("code", code)) ?: error("Computer unavailable.")
            loadAccounts(); "Account connected."
                    }; return@launch
                }
                delay(100)
            }
            failAccountSignIn("Sign-in could not finish; start again when chat is idle.")
        }
    }
    fun handleAccountCallback(uri: Uri?) {
        if (uri?.scheme != "msauth" || uri.host != "com.localfirst.assistant" || uri.path != "/k+71zY1PlQ+a2Hd9Wur3tSmBEcI=") return
        val sharedFlow = features.state.value.oauth
        if (sharedFlow?.get("provider")?.jsonPrimitive?.content == "microsoft") {
            val code = uri.getQueryParameter("code"); val returned = uri.getQueryParameter("state")
            if (code.isNullOrBlank() || returned.isNullOrBlank() || _state.value.privacy.incognito) features.cancelOAuth()
            else features.finishOAuth(code, returned, sharedFlow["flow_id"]?.jsonPrimitive?.content)
            openWorkspace(WorkspaceDestination.ACCOUNTS); return
        }
        if (_state.value.oauthFlow?.optString("provider") != "microsoft") { failAccountSignIn("No active Microsoft sign-in; start again."); return }
        val code = uri.getQueryParameter("code")
        val state = uri.getQueryParameter("state")
        if (code.isNullOrBlank() || state.isNullOrBlank()) failAccountSignIn("Microsoft sign-in was canceled or failed.") else finishAccountSignIn(code, state)
        openWorkspace(WorkspaceDestination.ACCOUNTS)
    }
    fun failAccountSignIn(message: String = "Sign-in canceled or unavailable. Check the app registration and try again.") {
        val flow = _state.value.oauthFlow
        _state.update { it.copy(oauthFlow = null, oauthLaunched = false, oauthCompleting = false, oauthResolutionFlow = null, error = message) }
        if (flow != null && !_state.value.privacy.incognito) viewModelScope.launch { runCatching { workspace?.request("/workspace/agent/accounts/oauth/${flow.optString("flow_id")}/cancel", "POST") } }
    }
    fun removeAccount(id: String) = workspaceAction {
        workspace?.request("/workspace/agent/accounts/$id", "DELETE") ?: error("Computer unavailable.")
        _state.update { it.copy(accountContent = null) }; loadAccounts(); "Account removed from FRIDAY."
    }
    fun readAccountMail(id: String) = workspaceAction { _state.update { it.copy(accountContent = JSONObject(workspace?.request("/workspace/agent/accounts/$id/mail") ?: error("Computer unavailable."))) }; "Inbox preview loaded." }
    fun readAccountMessage(id: String, message: String) = workspaceAction {
        _state.update { it.copy(accountContent = JSONObject(workspace?.request("/workspace/agent/accounts/$id/mail/${Uri.encode(message)}") ?: error("Computer unavailable."))) }; "Message loaded."
    }
    fun readAccountCalendar(id: String) = workspaceAction {
        val start = java.time.OffsetDateTime.now().toString(); val end = java.time.OffsetDateTime.now().plusDays(7).toString()
        _state.update { it.copy(accountContent = JSONObject(workspace?.request("/workspace/agent/accounts/$id/calendar?start=${Uri.encode(start)}&end=${Uri.encode(end)}") ?: error("Computer unavailable."))) }; "Calendar loaded."
    }

    fun proposeGroundedResearch() {
        val query = pendingRecallQuery.trim()
        val grounding = com.localfirst.assistant.grounding.GroundingPrecheck
        if (_state.value.busy || _state.value.workspaceBusy || _state.value.privacy.incognito || query.isBlank() || grounding.blocksWeb(query) || grounding.privateRequest(query)) return
        if (query.length > 7900) { _state.update { it.copy(error = "This research prompt exceeds the task limit. Use a focused public question.") }; return }
        proposeAgentTask("Research this public question: $query", listOf("Find primary authoritative sources", "Read relevant source passages and dates", "Check material claims, conflicting evidence and limits", "Cite supporting URLs and state uncertainty"))
        _state.update { it.copy(showWorkspace = true, workspaceDestination = WorkspaceDestination.ACTIVITY) }
    }
    fun discussAgentReport(id: String) {
        if (_state.value.privacy.incognito || _state.value.busy || !id.matches(Regex("[a-f0-9]{32}"))) return
        if (_state.value.draft.isNotBlank() || _state.value.draftAttachments.isNotEmpty()) {
            _state.update { it.copy(error = "Send or clear your draft before opening a report in chat.") }; return
        }
        _state.update { it.copy(showWorkspace = false, draft = "Read the report for FRIDAY task $id using get_agent_report, then help me discuss its findings.") }
    }
    /** Brings a native PC task's results into this chat via get_pc_task. */
    fun discussPcTask(id: String) {
        if (_state.value.privacy.incognito || _state.value.busy || !id.matches(Regex("[A-Za-z0-9_-]{1,100}"))) return
        if (_state.value.draft.isNotBlank() || _state.value.draftAttachments.isNotEmpty()) {
            _state.update { it.copy(error = "Send or clear your draft before reading a PC task in chat.") }; return
        }
        _state.update { it.copy(showWorkspace = false, draft = "Read PC task $id using get_pc_task, then help me with its results.") }
    }
    fun proposeAgentTask(prompt: String, plan: List<String>, schedule: JSONObject? = null, dataScopes: JSONArray? = null) = workspaceAction {
        val client = workspace ?: error("Computer unavailable.")
        client.request("/workspace/agent/tasks", "POST", JSONObject().put("prompt", prompt).put("plan", JSONArray(plan)).apply {
            schedule?.let { put("schedule", it) }; dataScopes?.takeIf { it.length() > 0 }?.let { put("data_scopes", it) }
        })
        loadAgentActivity(); "Plan saved for approval."
    }
    fun approveAgentTask(id: String, fingerprint: String) = workspaceAction {
        workspace?.request("/workspace/agent/tasks/$id/approve", "POST", JSONObject().put("fingerprint", fingerprint)) ?: error("Computer unavailable.")
        loadAgentActivity(id); "Task approved."
    }
    /** Opens FRIDAY's screen, at [taskId] when given. */
    private var pcRefreshJob: Job? = null

    fun refreshPc(sessionId: String? = _state.value.pcSessionId) {
        if (_state.value.privacy.incognito || pcRefreshJob?.isActive == true) return
        pcRefreshJob = viewModelScope.launch {
            try {
                val snapshot = withContext(Dispatchers.IO) {
                    val client = workspace ?: error("Computer unavailable")
                    PcSnapshot(
                        status = JSONObject(client.request("/workspace/pc/status")),
                        // Coding tasks live in Code, not in the PC task list.
                        sessions = jsonRows(JSONArray(client.request("/workspace/pc/sessions"))).filter { it.optString("agent") != "friday-code" },
                        schedules = runCatching { jsonRows(JSONArray(client.request("/workspace/pc/schedules"))) }.getOrDefault(emptyList()),
                        view = sessionId?.let { JSONObject(client.request("/workspace/pc/sessions/$it")) },
                    )
                }
                val mcp = withContext(Dispatchers.IO) {
                    runCatching { workspace?.let { JSONObject(it.request("/workspace/pc/mcp")) } }.getOrNull()
                }
                _state.update { current ->
                    if (current.privacy.incognito) current
                    else current.copy(pcStatus=snapshot.status, pcSessions=snapshot.sessions,
                        pcSchedules=snapshot.schedules, pcMcp=mcp,
                        pcSession=if (current.pcSessionId == sessionId) snapshot.view else current.pcSession, pcError=null)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { if(it.privacy.incognito)it else it.copy(pcError="The PC agent could not be reached. Check the computer connection and native OpenCode setup.") } }
        }
    }

    /** Cancels a scheduled PC task; runs keep their sessions. */
    fun cancelPcSchedule(id: String) {
        if (!id.matches(Regex("[a-f0-9]{32}"))) return
        pcAction {
            withContext(Dispatchers.IO) { workspace?.request("/workspace/pc/schedules/$id", "DELETE") ?: error("Computer unavailable") }
        }
    }

    /** Saves the PC's MAC address for Wake-on-LAN; blank clears it. */
    fun saveWakeMac(mac: String) {
        val trimmed = mac.trim().take(32)
        if (trimmed.isNotEmpty() && com.localfirst.assistant.phone.WakeOnLan.parseMac(trimmed) == null) {
            _state.update { it.copy(pcError = "Enter the MAC as six hex pairs, like AA:BB:CC:DD:EE:FF.") }; return
        }
        val updated = _state.value.settings.copy(pcMac = trimmed)
        settingsStore.save(updated)
        _state.update { it.copy(settings = updated, pcError = null) }
    }

    /** Sends a Wake-on-LAN packet; only works on the same Wi-Fi as the PC. */
    fun wakePc() {
        val context = app ?: return
        val mac = _state.value.settings.pcMac
        if (mac.isBlank() || _state.value.privacy.incognito || _state.value.pcBusy) return
        viewModelScope.launch {
            _state.update { it.copy(pcBusy = true, pcError = null) }
            try {
                val status = com.localfirst.assistant.phone.WakeOnLan.wake(context, mac)
                _state.update { it.copy(workspaceStatus = status) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(pcError = e.message ?: "The wake packet could not be sent.") } }
            finally { _state.update { it.copy(pcBusy = false) } }
        }
    }

    private fun pcAction(action: suspend () -> Unit) {
        if (_state.value.privacy.incognito || _state.value.pcBusy) return
        viewModelScope.launch {
            _state.update { it.copy(pcBusy=true, pcError=null) }
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(pcError="The PC request could not be confirmed. Check its current task state before trying again.") } }
            finally { _state.update { it.copy(pcBusy=false) }; refreshPc(); refreshChatPc() }
        }
    }

    /** Allows a new or changed operator MCP server to run, after reviewing it here. */
    fun confirmMcpServer(name: String) {
        if (!name.matches(Regex("[a-z0-9-]{1,32}"))) return
        pcAction {
            withContext(Dispatchers.IO) { workspace?.request("/workspace/pc/mcp/$name/confirm", "POST") ?: error("Computer unavailable") }
        }
    }

    private var pcChatJob: Job? = null

    /** Session ids linked from this chat's PC tool results, newest first. */
    fun chatPcIds(messages: List<Message> = _state.value.messages, limit: Int = 5): List<String> {
        val ids = LinkedHashSet<String>()
        for (message in messages) {
            if (message !is Message.ToolResult) continue
            if (message.name != "run_on_pc" && message.name != "get_pc_task") continue
            if (!message.success) continue
            val id = runCatching { JSONObject(message.content).optString("id") }.getOrNull().orEmpty()
            if (id.matches(Regex("[A-Za-z0-9_-]{1,100}"))) ids += id
        }
        return ids.toList().takeLast(limit).reversed()
    }

    /** Loads full views (status, approvals, results) for PC sessions linked from this chat. */
    fun refreshChatPc(ids: List<String>? = null) {
        if (_state.value.privacy.incognito || pcChatJob?.isActive == true) return
        val wanted = (ids ?: chatPcIds()).take(5)
        if (wanted.isEmpty()) {
            if (_state.value.pcChat.isNotEmpty()) _state.update { it.copy(pcChat=emptyMap()) }
            return
        }
        pcChatJob = viewModelScope.launch {
            try {
                val views = withContext(Dispatchers.IO) {
                    val client = workspace ?: error("Computer unavailable")
                    wanted.mapNotNull { id ->
                        runCatching { id to JSONObject(client.request("/workspace/pc/sessions/$id")) }.getOrNull()
                    }.toMap()
                }
                _state.update { current ->
                    if (current.privacy.incognito) current
                    else current.copy(pcChat=current.pcChat.filterKeys { it in wanted } + views, pcError=null)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Next poll retries; chat keeps its last snapshot. */ }
        }
    }

    private var pcStartRequest: Pair<String,String>? = null
    fun startPcTask(request: String) {
        val text=request.trim().take(20000)
        if(text.isEmpty())return
        val requestId=pcStartRequest?.takeIf { it.first==text }?.second ?: java.util.UUID.randomUUID().toString().also { pcStartRequest=text to it }
        pcAction {
            val result=withContext(Dispatchers.IO) {
                JSONObject(workspace?.request("/workspace/pc/sessions","POST",JSONObject().put("prompt",text).put("source","phone").put("request_id",requestId)) ?: error("Computer unavailable"))
            }
            pcStartRequest=null
            openPcTask(result.getString("id"))
        }
    }
    fun openPcTask(id: String) {
        if(_state.value.privacy.incognito)return
        _state.update { it.copy(pcSessionId=id,pcSession=null,showWorkspace=true,workspaceDestination=WorkspaceDestination.ACTIVITY) }
        refreshPc(id)
    }
    fun closePcTask() { _state.update { it.copy(pcSessionId=null,pcSession=null) };refreshPc(null) }
    fun sendPcMessage(text: String) = pcAction {
        val id=_state.value.pcSessionId ?: return@pcAction
        withContext(Dispatchers.IO) { workspace?.request("/workspace/pc/sessions/$id/messages","POST",JSONObject().put("prompt",text.trim())) ?: error("Computer unavailable") }
    }
    fun cancelPcTask() = pcAction {
        val id=_state.value.pcSessionId ?: return@pcAction
        withContext(Dispatchers.IO) { workspace?.request("/workspace/pc/sessions/$id/abort","POST") ?: error("Computer unavailable") }
    }
    fun replyPcPermission(id: String, reply: String, remember: Boolean = false) = pcAction {
        withContext(Dispatchers.IO) { workspace?.request("/workspace/pc/permissions/$id","POST",JSONObject().put("reply",reply).put("remember",remember)) ?: error("Computer unavailable") }
    }
    fun answerPcQuestion(id: String, answers: JSONArray?) = pcAction {
        withContext(Dispatchers.IO) {
            val route=if(answers==null)"reject" else "reply"
            // The public API uses POST /questions/id for answers, /reject for dismissal.
            val path="/workspace/pc/questions/$id" + if(route=="reject")"/reject" else ""
            workspace?.request(path,"POST",answers?.let { JSONObject().put("answers",it) }) ?: error("Computer unavailable")
        }
    }
    private var pcScreenGeneration = 0
    fun capturePcScreen() = pcAction {
        val context=app ?: return@pcAction
        val generation=++pcScreenGeneration
        val target=java.io.File(context.cacheDir,"pc-screen-${java.util.UUID.randomUUID()}.png")
        try {
            withContext(Dispatchers.IO) { workspace?.downloadPcScreenshot(target) ?: error("Computer unavailable") }
            if(generation!=pcScreenGeneration || _state.value.privacy.incognito || !_state.value.showWorkspace)return@pcAction
            val old=_state.value.pcScreen
            _state.update { it.copy(pcScreen=target.absolutePath,pcScreenAt=System.currentTimeMillis()) }
            old?.let { java.io.File(it).delete() }
        } finally { if(_state.value.pcScreen!=target.absolutePath)target.delete() }
    }
    fun closePcScreen() {
        pcScreenGeneration++
        val old=_state.value.pcScreen
        _state.update { it.copy(pcScreen=null) }
        old?.let { java.io.File(it).delete() }
    }

    fun savePcSettings(settings: JSONObject) = pcAction {
        val allowed=listOf("enabled","mode","computer_use","allow","deny")
        val body=JSONObject().apply { allowed.forEach { key -> if(settings.has(key))put(key,settings.get(key)) } }
        val result=withContext(Dispatchers.IO) { JSONObject(workspace?.request("/workspace/pc/settings","PUT",body) ?: error("Computer unavailable")) }
        _state.update { it.copy(pcStatus=result) };if(!result.optBoolean("enabled")||!result.optBoolean("computer_use"))closePcScreen()
    }

    fun openFriday(taskId: String? = null) {
        _state.update { it.copy(fridayTaskId = taskId, pcSessionId=null, pcSession=null) }
        openWorkspace(WorkspaceDestination.ACTIVITY)
    }

    /** A concrete human request from FRIDAY's ask box starts native PC work. */
    fun askFriday(request: String) = startPcTask(request)

    private var fridayPoll: Job? = null

    /** Refreshes FRIDAY's tasks and what her computer is doing, quietly in the background. */
    fun pollFriday() {
        val client = workspace ?: return
        if (fridayPoll?.isActive == true || _state.value.privacy.incognito) return
        if (_state.value.pcStatus != null) refreshPc()
        refreshChatPc()
        fridayPoll = viewModelScope.launch {
            try {
                val health = JSONObject(client.request("/workspace/agent/health"))
                val tasks = JSONArray(client.request("/workspace/agent/tasks")).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
                val running = tasks.firstOrNull { it.optString("status") == "running" }
                val live = running?.let { task ->
                    val id = task.getString("id")
                    val previous = _state.value.fridayLive?.takeIf { it.taskId == id }
                    var after = previous?.lastSeq ?: 0L
                    var activity = previous?.activity ?: "Getting started"
                    var shotId = previous?.screenshotId
                    var shotUrl = previous?.screenshotUrl
                    while (true) {
                        val events = JSONArray(client.request("/workspace/agent/tasks/$id/events?limit=200&after=$after"))
                        for (i in 0 until events.length()) {
                            val event = events.getJSONObject(i)
                            after = event.getLong("seq")
                            fridayActivity(event)?.let { activity = it }
                            if (event.optString("kind") == "screenshot") event.optJSONObject("data")?.let { shotId = it.optString("id"); shotUrl = it.optString("url") }
                        }
                        if (events.length() < 200) break
                    }
                    FridayLive(id, activity, shotId, shotUrl, after)
                }
                _state.update { it.copy(
                    agentReady = health.optBoolean("ready"), agentDetail = health.optString("detail"),
                    agentOutgoingReady = health.optBoolean("outgoing_ready"), agentOutgoingBusy = health.optInt("active_outgoing") > 0,
                    agentTasks = tasks, fridayLive = live,
                ) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { /* The PC may be asleep; the next poll tries again. */ }
        }
    }

    fun cancelAgentTask(id: String) = workspaceAction {
        workspace?.request("/workspace/agent/tasks/$id/cancel", "POST") ?: error("Computer unavailable.")
        loadAgentActivity(id); "Task cancelled."
    }
    fun approveAgentAction(taskId: String, id: String, fingerprint: String, reviewFingerprint: String) = workspaceAction {
        workspace?.request("/workspace/agent/actions/$id/approve", "POST", JSONObject().put("fingerprint", fingerprint).put("review_fingerprint", reviewFingerprint)) ?: error("Computer unavailable.")
        loadAgentActivity(taskId); "Exact action approved for one submission. Check its receipt in Activity."
    }
    suspend fun loadAgentScreenshot(taskId: String, id: String): File = withContext(Dispatchers.IO) {
        require(!_state.value.privacy.incognito) { "Activity is unavailable in incognito." }
        require(taskId.matches(Regex("[a-f0-9]{32}")) && id.matches(Regex("[a-f0-9]{32}")))
        val directory = File(app?.cacheDir ?: error("App storage unavailable."), "agent-previews").apply { mkdirs() }
        val target = File(directory, "$taskId-$id.png")
        if (!target.isFile) workspace?.downloadAgentScreenshot(taskId, id, target) ?: error("Computer unavailable.")
        directory.listFiles()?.sortedByDescending { it.lastModified() }?.drop(20)?.filter { it != target }?.forEach(File::delete)
        target
    }

    private fun workspaceAction(allowDuringChat: Boolean = false, quiet: Boolean = false, action: suspend () -> String): Job? {
        if (_state.value.workspaceBusy || _state.value.busy && !allowDuringChat) return null
        if (_state.value.privacy.incognito) { _state.update { it.copy(error = "Leave incognito before managing saved workspace data.") }; return null }
        _state.update { it.copy(workspaceBusy = true, workspaceStatus = null, workspaceError = null) }
        return viewModelScope.launch {
            try {
                val status = withContext(Dispatchers.IO) { action() }
                _state.update { it.copy(workspaceStatus = status, knowledge = knowledgeStore?.load() ?: Knowledge()) }
                refreshConversationList()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(workspaceStatus = e.message ?: "Workspace request failed.", workspaceError = e.message ?: "Workspace request failed.", error = if (quiet || it.showWorkspace) it.error else e.message ?: "Workspace request failed.") } }
            finally { _state.update { it.copy(workspaceBusy = false) } }
        }
    }

    fun refreshWorkspace() = workspaceAction {
        val client = workspace ?: error("Workspace unavailable.")
        val health = JSONObject(client.request("/workspace/health"))
        val services = runCatching { JSONObject(client.request("/health")) }.getOrNull()
        services?.optBoolean("context_managed", false)?.let { managed ->
            contextManaged = managed
            session.contextManaged = managed
        }
        val jobs = JSONArray(client.request("/workspace/jobs"))
        val tasks = (0 until jobs.length()).map { BackgroundTask.from(jobs.getJSONObject(it)) }
        val fileList = JSONArray(client.request("/workspace/files"))
        val files = (0 until fileList.length()).map { WorkspaceFile.from(fileList.getJSONObject(it)) }
        _state.update { it.copy(tasks = tasks, workspaceFiles = files) }
        "Computer online · Python sandbox ${if (health.optBoolean("sandbox")) "available" else "unavailable"} · Model/search/fetch ${if (services?.optBoolean("ok") == true) "healthy" else "check Settings or computer services"}"
    }
    fun saveMemory(text: String): Job? {
        val old = _state.value.memoryEdit
        return saveMemory(text, old?.optString("id"), old?.optString("category") ?: if (text.contains("prefer", true)) "preference" else "other",
            old?.optString("scope").orEmpty(), old?.optInt("pinned", 1)?.let { it != 0 } ?: true)
    }
    fun saveMemory(text: String, id: String?, category: String, memoryScope: String, pinned: Boolean) = workspaceAction {
        sharedWorkspace().saveMemory(text, id, category, memoryScope, pinned)
        _state.update { it.copy(memoryEdit = null) }; refreshMemory(); "Memory saved."
    }
    fun editMemory(memory: JSONObject?) { _state.update { it.copy(memoryEdit = memory) } }
    fun forgetMemory(id: String) = workspaceAction { sharedWorkspace().forgetMemory(id); refreshMemory(); "Memory deleted. Its original source is excluded from recall to prevent it resurfacing." }
    private fun jsonRows(array: JSONArray): List<JSONObject> = (0 until array.length()).map { array.getJSONObject(it) }
    private val memoryMigration = kotlinx.coroutines.sync.Mutex()
    private suspend fun migrateLegacyMemory() {
        memoryMigration.lock()
        try {
            val client = workspace ?: return
            val store = knowledgeStore ?: return
            val legacy = withContext(Dispatchers.IO) { store.load() }
            if (legacy.memories.isEmpty()) return
            val rows = JSONArray().apply { legacy.memories.forEach { put(JSONObject().put("text", it.text)) } }
            val result = JSONObject(client.request("/workspace/memory/legacy", "POST", JSONObject().put("memories", rows), timeoutMs = 30000))
            if (result.optInt("skipped") == 0) withContext(Dispatchers.IO) { val latest = store.load(); store.save(latest.copy(memories = latest.memories.filter { m -> legacy.memories.none { it.id == m.id } })) }
        } finally { memoryMigration.unlock() }
    }
    private var memoryRefreshJob: Job? = null
    private var memoryMoreJob: Job? = null
    private var memoryQuery = ""
    private suspend fun memoryPage(client: WorkspaceClient, query: String, offset: Int, limit: Int) =
        jsonRows(JSONArray(client.request("/workspace/memory/memories?q=" + java.net.URLEncoder.encode(query, "UTF-8") + "&offset=$offset&limit=$limit")))
    fun refreshMemory(query: String = memoryQuery): Job? {
        if (memoryRefreshJob?.isActive == true && query == memoryQuery) return memoryRefreshJob
        memoryRefreshJob?.cancel()
        val sameQuery = query == memoryQuery
        memoryQuery = query
        memoryRefreshJob = viewModelScope.launch {
            try {
                migrateLegacyMemory()
                val client = workspace ?: return@launch
                val summary = JSONObject(client.request("/workspace/memory"))
                // Reload as many memories as are already on screen, so a periodic refresh keeps the scroll position.
                val wanted = if (sameQuery) maxOf(MEMORY_PAGE, _state.value.pcMemories.size) else MEMORY_PAGE
                val facts = mutableListOf<JSONObject>()
                while (facts.size < wanted) {
                    val limit = minOf(MEMORY_PAGE_MAX, wanted - facts.size)
                    val page = memoryPage(client, query, facts.size, limit)
                    facts += page
                    if (page.size < limit) break
                }
                val suggestions = JSONArray(client.request("/workspace/memory/suggestions"))
                val situations = JSONArray(client.request("/workspace/memory/situations"))
                memoryQuery = query
                _state.update { it.copy(memorySummary = summary, pcMemories = facts, pcMemoriesMore = facts.size >= wanted, memorySuggestions = jsonRows(suggestions), memorySituations = jsonRows(situations)) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(workspaceStatus = "PC memory: ${e.message}") } }
        }
        return memoryRefreshJob
    }
    /** Appends the next page of approved memories when the list is scrolled to its end. */
    fun loadMoreMemories() {
        if (memoryMoreJob?.isActive == true) return
        memoryMoreJob = viewModelScope.launch {
            try {
                memoryRefreshJob?.join()
                val client = workspace ?: return@launch
                val loaded = _state.value.pcMemories
                if (!_state.value.pcMemoriesMore) return@launch
                val page = memoryPage(client, memoryQuery, loaded.size, MEMORY_PAGE)
                val seen = loaded.mapTo(HashSet()) { it.getString("id") }
                _state.update { s -> if (s.pcMemories !== loaded) s else s.copy(pcMemories = loaded + page.filter { it.getString("id") !in seen }, pcMemoriesMore = page.size == MEMORY_PAGE) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(workspaceStatus = "PC memory: ${e.message}") } }
        }
    }
    fun resolveSituation(id: String) = workspaceAction { workspace?.request("/workspace/memory/situations/$id", "PATCH", JSONObject().put("status", "resolved")); refreshMemory(); "Situation marked resolved." }
    fun forgetSituation(id: String) = workspaceAction { workspace?.request("/workspace/memory/situations/$id", "DELETE"); refreshMemory(); "Situation forgotten and its source excluded from recall." }
    fun setMemorySetting(key: String, enabled: Boolean) = workspaceAction { sharedWorkspace().memorySetting(key, enabled); refreshMemory(); "Memory settings updated." }
    fun stageChatGptImport(uri: Uri) = workspaceAction {
        val preview = JSONObject(workspace?.stageChatGptExport(uri) ?: error("PC memory unavailable."))
        _state.update { it.copy(importPreview = preview) }; "Export preview ready. Nothing imported yet."
    }
    fun commitChatGptImport(extract: Boolean) = workspaceAction {
        val id = _state.value.importPreview?.getString("id") ?: error("Choose an export first.")
        val result = JSONObject(workspace?.request("/workspace/memory/imports/$id", "POST", JSONObject().put("extract", extract)) ?: error("PC memory unavailable."))
        _state.update { it.copy(importPreview = null) }; refreshMemory(); refreshArchive(); "Imported ${result.optInt("imported")} chats on the PC; ${result.optInt("duplicates")} duplicates skipped. Memory suggestions appear as they are processed."
    }
    fun discardChatGptImport() = workspaceAction { _state.value.importPreview?.optString("id")?.let { workspace?.request("/workspace/memory/imports/$it", "DELETE") }; _state.update { it.copy(importPreview = null) }; "Import preview discarded." }
    fun reviewMemory(id: String, accept: Boolean, text: String? = null) = workspaceAction { workspace?.request("/workspace/memory/suggestions/$id", "POST", JSONObject().put("accept", accept).apply { text?.let { put("text", it) } }); refreshMemory(); if (accept) "Memory approved." else "Suggestion dismissed." }
    fun refreshArchive(query: String = _state.value.archiveQuery, offset: Int = 0): Job {
        _state.update { it.copy(archiveQuery = query, archiveOffset = offset) }
        return viewModelScope.launch {
            try {
                val rows = JSONArray(workspace?.request("/workspace/memory/sources?q=" + java.net.URLEncoder.encode(query, "UTF-8") + "&offset=$offset") ?: return@launch)
                if (_state.value.archiveQuery == query && _state.value.archiveOffset == offset) _state.update { it.copy(archiveSources = jsonRows(rows)) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(workspaceStatus = e.message) } }
        }
    }
    fun closeMemorySource() { _state.update { it.copy(archiveSource = null) } }
    fun loadMoreArchiveSources() = workspaceAction {
        val old = _state.value.archiveSources
        val rows = JSONArray(workspace?.request("/workspace/memory/sources?offset=${old.size}") ?: error("PC archive unavailable."))
        _state.update { it.copy(archiveSources = (old + jsonRows(rows)).distinctBy { row -> row.getString("id") }) }
        "Archive sources loaded."
    }
    fun openMemorySource(id: String) = workspaceAction {
        val source = JSONObject(sharedWorkspace().source(id).toString())
        _state.update { it.copy(archiveSource = source) }; "Source loaded."
    }
    fun excludeMemorySource(id: String, excluded: Boolean) = workspaceAction { sharedWorkspace().excludeSource(id, excluded); _state.update { it.copy(archiveSource = it.archiveSource?.apply { put("excluded", excluded) }) }; refreshArchive(); "Recall source updated." }
    fun deleteMemorySource(id: String) = workspaceAction { workspace?.request("/workspace/memory/sources/$id", "DELETE"); _state.update { it.copy(archiveSource = null) }; refreshArchive(); refreshMemory(); "PC archive source deleted. Approved memories remain separately managed." }
    fun extractMemorySource(id: String) = workspaceAction { workspace?.request("/workspace/memory/sources/$id/extract", "POST", JSONObject()); refreshMemory(); "Source queued for memory suggestions." }
    fun continueMemorySource() {
        val source = _state.value.archiveSource ?: return
        if (_state.value.busy || _state.value.workspaceBusy) return
        val rows = source.getJSONArray("messages")
        val messages = (0 until rows.length()).map { i -> val m = rows.getJSONObject(i); if (m.getString("role") == "user") Message.User(m.getString("content")) else Message.Assistant(m.getString("content")) }
        viewModelScope.launch {
            val id = UUID.randomUUID().toString(); val now = clock()
            withContext(Dispatchers.IO) { conversationStore.save(StoredConversation(ConversationSummary(id, source.optString("title"), now, now), messages)) }
            _state.update { it.copy(showWorkspace = false) }; switchTo(id)
        }
    }
    private suspend fun archiveCurrentChat(current: ChatUiState) {
        if (!current.privacy.persist) return
        val id = current.conversationId ?: return
        val rows = JSONArray().apply { current.messages.forEach { m -> when (m) { is Message.User -> put(JSONObject().put("role", "user").put("content", m.content)); is Message.Assistant -> put(JSONObject().put("role", "assistant").put("content", m.content)); else -> Unit } } }
        try { workspace?.request("/workspace/memory/chats", "POST", JSONObject().put("id", id).put("title", current.title.take(200)).put("scope", current.projectId.orEmpty()).put("messages", rows).put("created", createdAt / 1000.0).put("updated", clock() / 1000.0), timeoutMs = 10000) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { _state.update { it.copy(recallStatus = "Reply saved on the phone; PC history indexing will retry after the next reply.") } }
    }
    fun indexExistingChats() = workspaceAction {
        val client = workspace ?: error("PC memory unavailable.")
        var count = 0
        for (summary in conversationStore.list()) {
            val chat = conversationStore.load(summary.id) ?: continue
            val rows = JSONArray().apply { chat.messages.forEach { m -> when (m) { is Message.User -> put(JSONObject().put("role", "user").put("content", m.content)); is Message.Assistant -> put(JSONObject().put("role", "assistant").put("content", m.content)); else -> Unit } } }
            client.request("/workspace/memory/chats", "POST", JSONObject().put("id", summary.id).put("title", summary.title.take(200)).put("scope", summary.projectId.orEmpty()).put("messages", rows).put("created", summary.createdAt / 1000.0).put("updated", summary.updatedAt / 1000.0)); count++
        }
        refreshMemory(); "$count existing chats indexed on the PC."
    }

    fun saveProject(id: String?, name: String, instructions: String, context: String, expectedProjects: List<AssistantProject>? = null) = workspaceAction {
        val store = knowledgeStore ?: error("Knowledge unavailable.")
        val current = store.load()
        require(expectedProjects == null || current.projects == expectedProjects) { "Projects changed during editing. Reopen the project and try again." }
        store.save(current.withProject(id ?: UUID.randomUUID().toString(), name, instructions, context))
        "Project saved."
    }
    fun deleteProject(id: String) = workspaceAction {
        val store = knowledgeStore ?: error("Knowledge unavailable.")
        val k = store.load(); store.save(k.copy(projects = k.projects.filterNot { it.id == id }))
        if (_state.value.projectId == id) _state.update { it.copy(projectId = null) }
        "Project deleted. Chats retained."
    }
    fun selectProject(id: String?) {
        if (_state.value.busy) return
        _state.update { it.copy(projectId = id) }
        viewModelScope.launch { persist() }
    }
    /** Gets the PC loading its image model when someone is about to make an image (it may have lent the card to video). */
    fun warmImages() {
        viewModelScope.launch(Dispatchers.IO) { runCatching { workspace?.request("/workspace/images/warm", "POST", JSONObject()) } }
    }

    fun setImageMode(enabled: Boolean) {
        if (_state.value.busy || _state.value.editingIndex != null) return
        _state.update { it.copy(imageMode = enabled, showWorkspace = false) }
        if (enabled) warmImages()
        if (enabled) viewModelScope.launch {
            runCatching {
                val files = JSONArray(workspace?.request("/workspace/files") ?: return@launch)
                _state.update { it.copy(workspaceFiles = (0 until files.length()).map { n -> WorkspaceFile.from(files.getJSONObject(n)) }) }
            }
        }
    }

    fun saveImageSettings(settings: com.localfirst.assistant.workspace.ImageSettings) {
        val client = workspace ?: return
        client.imageSettings.save(settings, client.serverIdentity)
        _state.update { it.copy(imageSettings = settings, workspaceStatus = "Image settings saved.") }
    }
    private var imageRefreshJob: Job? = null
    fun refreshImages() {
        if (imageRefreshJob?.isActive == true) return
        imageRefreshJob = viewModelScope.launch {
            runCatching {
                val jobs = JSONArray(workspace?.request("/workspace/images") ?: return@launch)
                val gpu = JSONObject(workspace?.request("/workspace/images/health") ?: "{}")
                workspace?.imageStatus?.value = gpu.optString("phase").takeUnless { it == "chat_ready" || it.isBlank() }?.replace('_', ' ')
                _state.update { it.copy(imageJobs = (0 until jobs.length()).map { n -> jobs.getJSONObject(n) }) }
            }.onFailure { error -> _state.update { it.copy(workspaceStatus = "Could not load images: ${error.message}") } }
        }
    }
    fun cancelImage(id: String) { viewModelScope.launch { runCatching { workspace?.request("/workspace/images/$id/cancel", "POST", JSONObject()) }.onFailure { _state.update { s -> s.copy(workspaceStatus = it.message) } }; refreshImages() } }
    fun removeImageJob(id: String) = workspaceAction { workspace?.request("/workspace/images/$id", "DELETE"); refreshImages(); "Image history entry removed; file stays in Library." }
    suspend fun loadImage(id: String): File {
        require(id.matches(Regex("[a-f0-9]{32}"))) { "Invalid image id" }
        val context = app ?: error("Image preview unavailable")
        val file = File(context.cacheDir, if (_state.value.privacy.incognito) "incognito/generated-images/$id.png" else "generated-images/$id.png")
        if (!file.isFile) workspace?.download(id, file) ?: error("Image server unavailable")
        return file
    }

    fun projectDocumentText(): String = session.snapshot().filterIsInstance<Message.User>()
        .flatMap { it.attachments }.filter { !it.text.isNullOrBlank() }.distinctBy { it.id }
        .joinToString("\n\n") { "${it.name}\n${it.text}" }

    fun addProjectFiles(id: String) = workspaceAction {
        val store = knowledgeStore ?: error("Knowledge unavailable.")
        val k = store.load()
        val files = session.snapshot().filterIsInstance<Message.User>().flatMap { it.attachments }
            .filter { !it.text.isNullOrBlank() }.distinctBy { it.id }
        require(files.isNotEmpty()) { "Attach a readable document to this chat first." }
        store.save(k.copy(projects = k.projects.map { if (it.id == id) it.copy(context = (it.context + "\n" + files.joinToString("\n\n") { a -> "${a.name}\n${a.text}" }).take(60000)) else it }))
        "Chat document text added to project context."
    }
    fun syncChats() = runChatSync()
    private fun runChatSync(automatic: Boolean = false) = workspaceAction(quiet = automatic) {
        val conflicts = chatSync?.sync() ?: error("Sync unavailable.")
        _state.update { it.copy(syncConflicts = conflicts) }
        // Reload the open chat only when it has no in-flight edits.
        _state.value.conversationId?.let { id ->
            val c = conversationStore.load(id)
            session = newSession(c?.messages ?: emptyList())
            createdAt = c?.summary?.createdAt ?: 0
            _state.update { it.copy(conversationId = c?.summary?.id, messages = c?.messages ?: emptyList(), title = c?.summary?.title ?: "New chat", projectId = c?.summary?.projectId) }
        }
        if (conflicts.isEmpty()) "History, projects, and preferences synced. Memory is shared on the computer." else "Choose which version to keep for ${conflicts.size} conflict(s)."
    }
    fun resolveSync(conflict: SyncConflict, phone: Boolean) = workspaceAction {
        chatSync?.resolve(conflict, phone)
        _state.update { it.copy(syncConflicts = it.syncConflicts.filterNot { c -> c.id == conflict.id }) }
        "Conflict resolved. Sync again to refresh the open chat."
    }
    fun scheduleTask(prompt: String, delayMinutes: Int, intervalMinutes: Int) =
        scheduleTaskAt(prompt, clock() + delayMinutes.coerceAtLeast(0) * 60000L, intervalMinutes * 60)

    fun scheduleTaskAt(prompt: String, runAt: Long, intervalSeconds: Int) = workspaceAction {
        sharedWorkspace().scheduleTask(prompt, runAt, intervalSeconds)
        app?.let {
            if (android.os.Build.VERSION.SDK_INT >= 33) withContext(Dispatchers.Main) {
                com.localfirst.assistant.phone.PermissionBroker.ensure(it, android.Manifest.permission.POST_NOTIFICATIONS)
            }
            TaskNotifications.enable(it)
        }
        val jobs = JSONArray((workspace ?: error("Workspace unavailable.")).request("/workspace/jobs"))
        _state.update { it.copy(tasks = (0 until jobs.length()).map { i -> BackgroundTask.from(jobs.getJSONObject(i)) }) }
        "Task scheduled."
    }
    fun manageTask(id: String, action: String) = workspaceAction {
        sharedWorkspace().taskAction(id, action)
        val jobs = JSONArray((workspace ?: error("Workspace unavailable.")).request("/workspace/jobs"))
        _state.update { it.copy(tasks = (0 until jobs.length()).map { i -> BackgroundTask.from(jobs.getJSONObject(i)) }) }
        "Task $action requested."
    }
    /** Attaches a saved Library file to the draft by reference; no bytes are downloaded or uploaded. */
    private suspend fun reuseSavedFile(id: String): String {
        require(Regex("[a-f0-9]{32}").matches(id)) { "Unknown file." }
        val current = _state.value
        require(current.draftAttachments.size < MAX_ATTACHMENTS) { "You can attach up to $MAX_ATTACHMENTS files per message." }
        val info = JSONObject((workspace ?: error("Workspace unavailable.")).request("/workspace/files/$id/reference"))
        val fileId = info.getString("id")
        val name = info.optString("name", "file")
        val mime = info.optString("mime", "application/octet-stream")
        val image = mime.startsWith("image/")
        val attachment = Attachment(
            id = fileId,
            kind = if (image) AttachmentKind.IMAGE else AttachmentKind.DOCUMENT,
            name = name,
            mimeType = mime,
            path = if (image) "remote:$fileId" else null,
            text = info.optString("text", null),
            pageImages = buildList {
                val pages = info.optJSONArray("pageImageIds")
                for (i in 0 until (pages?.length() ?: 0)) add("remote:" + pages.getString(i))
            },
            note = info.optString("note", null)
                ?: if (!image && !info.has("text")) "Use the file tool to inspect this document." else null,
            remoteFileId = fileId,
        )
        _state.update {
            it.copy(draftAttachments = it.draftAttachments + DraftAttachment(UUID.randomUUID().toString(), name, attachment.kind, DraftStatus.READY, attachment))
        }
        return "Added $name to this chat."
    }
    fun deleteWorkspaceFile(id: String) = workspaceAction {
        workspace?.request("/workspace/files/$id", "DELETE") ?: error("Workspace unavailable.")
        _state.update { it.copy(workspaceFiles = it.workspaceFiles.filterNot { f -> f.id == id }) }
        "File deleted from the computer."
    }
    fun removeTask(id: String) = workspaceAction {
        sharedWorkspace().taskAction(id, "delete")
        _state.update { it.copy(tasks = it.tasks.filterNot { t -> t.id == id }) }
        "Task removed."
    }
    fun exportBackup(uri: Uri) = workspaceAction { backups?.export(uri); "Backup exported without credentials." }
    fun restoreBackup(uri: Uri) = workspaceAction { "Restored ${backups?.restore(uri) ?: 0} chats as new copies." }
    fun exportChat(uri: Uri) = workspaceAction {
        backups?.markdown(_state.value.conversationId ?: error("Save a chat first."), uri); "Chat exported."
    }
    fun checkUpdate() = workspaceAction {
        val info = JSONObject(workspace?.request("/workspace/release") ?: error("Workspace unavailable."))
        "Published version ${info.getString("versionName")}. Your app: " + app?.packageManager?.getPackageInfo(app.packageName, 0)?.versionName
    }
    fun installUpdate() = workspaceAction { workspace?.installUpdate() ?: error("Workspace unavailable.") }
    fun openArtifact(uri: String) = workspaceAction { workspace?.openArtifact(uri); "File downloaded." }
    fun reuseWorkspaceFile(id: String) = workspaceAction { reuseSavedFile(id) }

    // ---- settings ------------------------------------------------------------

    fun openSettings() {
        _state.update { it.copy(showSettings = true, settings = settingsStore.load(), settingsError = null) }
    }

    fun dismissSettings() {
        _state.update { it.copy(showSettings = false, settingsError = null) }
    }

    fun saveSettings(settings: ServerSettings) {
        if (_state.value.workspaceBusy) { _state.update { it.copy(settingsError = "Wait for the workspace operation to finish.") }; return }
        val error = settings.validate()
        if (error != null) {
            _state.update { it.copy(settingsError = error, showSettings = true) }
            return
        }
        val normalized = settings.copy(
            baseUrl = settings.baseUrl.trim(),
            model = settings.model.trim(),
            apiKey = settings.apiKey.trim(),
            searchBaseUrl = settings.searchBaseUrl.trim(),
            searchApiKey = settings.searchApiKey.trim(),
        )
        settingsStore.save(normalized)
        provider = providers(normalized)
        session.modelProvider = provider
        onSettingsSaved(normalized)
        app?.let { context ->
            if (!normalized.androidAuto) CarMessaging.clear(context)
            else if (!_state.value.settings.androidAuto && CarMessaging.connected.value) CarMessaging.greet(context)
        }
        _state.update { it.copy(settings = normalized, showSettings = false, settingsError = null, error = null) }
        viewModelScope.launch {
            if (normalized.wakeWord && app != null &&
                !com.localfirst.assistant.phone.PermissionBroker.isGranted(app, android.Manifest.permission.RECORD_AUDIO) &&
                !com.localfirst.assistant.phone.PermissionBroker.ensure(app, android.Manifest.permission.RECORD_AUDIO)) {
                val reverted = normalized.copy(wakeWord = false)
                settingsStore.save(reverted)
                _state.update { it.copy(settings = reverted, error = "Microphone permission is needed for the wake phrase; it was left off.") }
            }
            syncWakeWord()
        }
    }

    companion object {
        /** The fastest a streamed reply redraws: about 10 times a second. */
        private const val STREAM_FRAME_MS = 100L
        fun openAiProvider(settings: ServerSettings): ModelProvider {
            return OpenAiCompatibleModelProvider(
                OpenAiCompatibleConfig(
                    baseUrl = settings.baseUrl.trim(),
                    model = settings.model.trim(),
                    apiKey = settings.apiKey.trim().ifEmpty { null },
                    connectTimeoutMillis = CONNECT_TIMEOUT_MILLIS,
                    readTimeoutMillis = settings.timeoutSeconds.coerceIn(
                        ServerSettings.MIN_TIMEOUT_SECONDS,
                        ServerSettings.MAX_TIMEOUT_SECONDS,
                    ) * 1000,
                ),
            )
        }

        private const val CONNECT_TIMEOUT_MILLIS = 10_000
        private const val CAR_REPLY_CHARS = 1_200
        const val MAX_ATTACHMENTS = 6
    }
}

class ChatViewModelFactory(
    private val app: Application,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        val settingsStore = ServerSettingsStore(app)
        val volume = AndroidMediaVolume(app)
        val search = HttpSearchService(settingsStore.load().toSearchConfig())
        val conversations = FileConversationStore(File(app.filesDir, "conversations"))
        val knowledge = KnowledgeStore(File(app.filesDir, "knowledge.json"))
        val workspace = WorkspaceClient(app, settingsStore::load)
        var created: ChatViewModel? = null
        val phoneUse = com.localfirst.assistant.phone.PhoneUseController(app, com.localfirst.assistant.phone.PhoneUseSettings.get(app))
        val phoneUseDriver = com.localfirst.assistant.phone.AndroidPhoneUseDriver(app) { created?.state?.value?.privacy?.incognito == true }
        val registry = ToolRegistry().apply {
            workspaceTools(workspace, knowledge, conversations).forEach(::register)
            register(SetMediaVolumeTool { level -> volume.setPercent(level) })
            register(GroundedWebSearchTool(workspace))
            phoneTools(AndroidPhoneActions(app)).forEach(::register)
            com.localfirst.assistant.tools.phoneuse.phoneUseTools(phoneUseDriver, phoneUse::active) { phoneUse.settings.state.value.screenshots }.forEach(::register)
        }
        return ChatViewModel(
            settingsStore = settingsStore,
            conversationStore = conversations,
            toolRegistry = registry,
            providers = ChatViewModel.Companion::openAiProvider,
            onSettingsSaved = { saved -> search.config = saved.toSearchConfig() },
            voiceEngines = VoiceEngines(app),
            attachments = AttachmentImporter(app),
            knowledgeStore = knowledge,
            workspace = workspace,
            chatSync = ChatSync(app, workspace, conversations, knowledge),
            backups = BackupService(app, conversations, knowledge),
            app = app,
            phoneUse = phoneUse,
            phoneUseDriver = phoneUseDriver,
            appearance = com.localfirst.assistant.settings.AppearanceSettingsStore(app).state::value,
        ).also { created = it } as T
    }
}

internal fun ServerSettings.toSearchConfig(): SearchServiceConfig {
    return SearchServiceConfig(
        baseUrl = searchBaseUrl.trim(),
        apiKey = searchApiKey.trim().ifEmpty { null },
        connectTimeoutMillis = 10_000,
        readTimeoutMillis = 60_000,
    )
}
