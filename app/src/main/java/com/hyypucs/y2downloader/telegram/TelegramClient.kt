package com.hyypucs.y2downloader.telegram

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A TDLib-level failure, carrying Telegram's own message. */
class TelegramException(message: String, val code: Int = 0) : Exception(message)

/** Not logged in (or the session is gone) when an API needed one. */
class TelegramLoginRequiredException :
    Exception("텔레그램 로그인이 필요합니다")

/** One downloadable attachment of a Telegram message. */
data class TelegramAttachment(
    /** "동영상" | "파일" | "움짤" | "음악" | "사진" */
    val kindLabel: String,
    val fileId: Int,
    val fileName: String,
    val mimeType: String,
    /** Total size when TDLib already knows it, else 0. */
    val sizeBytes: Long,
    /** "1920×1080 · 12:34" style detail, may be empty. */
    val metaLabel: String,
)

/** A message link resolved to its chat, caption and attachments. */
data class TelegramMessageInfo(
    val chatId: Long,
    val messageId: Long,
    val chatTitle: String,
    val caption: String,
    val attachments: List<TelegramAttachment>,
)

/** Everything the download service needs to fetch one attachment. */
data class TelegramDownloadRef(
    val chatId: Long,
    val messageId: Long,
    val fileId: Int,
    val fileName: String,
    val mimeType: String,
    val expectedSize: Long,
)

/**
 * The app's single TDLib client and its authorization state machine.
 *
 * The session lives in TDLib's own database under the app's files
 * directory, so a login survives restarts until the user logs out.
 * Phone numbers, codes and passwords pass straight through to TDLib
 * calls — they are never logged or persisted by this class.
 */
object TelegramClient {

    sealed interface AuthState {
        /** No api keys stored yet — login cannot start. */
        data object NotConfigured : AuthState
        /** Client created, first state not seen yet. */
        data object Starting : AuthState
        data object WaitPhoneNumber : AuthState
        data class WaitCode(val phoneNumber: String) : AuthState
        data class WaitPassword(val hint: String) : AuthState
        /** QR login was requested by TDLib; approve via [link]. */
        data class WaitOtherDevice(val link: String) : AuthState
        /** New-number sign-up, which this app does not do. */
        data object WaitRegistration : AuthState
        data class Ready(val displayName: String) : AuthState
        data object LoggingOut : AuthState
        /** Logged out (or closed); keys exist, login can restart. */
        data object LoggedOut : AuthState
    }

    private val _authState = MutableStateFlow<AuthState>(AuthState.NotConfigured)
    val authState: StateFlow<AuthState> = _authState

    /** Last one-shot auth notice (wrong code, TDLib error, …). */
    private val _authNotice = MutableStateFlow<String?>(null)
    val authNotice: StateFlow<String?> = _authNotice

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var client: Client? = null

    /** Set when the client must be recreated after it fully closes. */
    @Volatile
    private var recreateAfterClose = false

    /** Latest known state of files TDLib told us about (UpdateFile). */
    private val fileStates = ConcurrentHashMap<Int, TdApi.File>()

    val isReady: Boolean
        get() = _authState.value is AuthState.Ready

    /** TDLib's working directory (database + downloaded files). */
    fun baseDir(context: Context): File =
        File(context.applicationContext.filesDir, "tdlib").apply { mkdirs() }

    fun filesDir(context: Context): File =
        File(baseDir(context), "files").apply { mkdirs() }

    /**
     * Idempotent startup: with stored keys, spin the client up so an
     * existing session restores itself (state flows to Ready without
     * any input). Without keys, stay NotConfigured.
     */
    fun init(context: Context) {
        appContext = context.applicationContext
        if (TelegramPrefs.apiKeys(context) == null) {
            _authState.value = AuthState.NotConfigured
            return
        }
        ensureClient()
    }

    @Synchronized
    fun ensureClient() {
        if (client != null) return
        val ctx = appContext ?: return
        if (TelegramPrefs.apiKeys(ctx) == null) {
            _authState.value = AuthState.NotConfigured
            return
        }
        // libtdjni ships for arm64-v8a only; on any other ABI
        // Client.create throws UnsatisfiedLinkError. Degrade to
        // "feature unavailable" instead of crashing app startup.
        val created = runCatching {
            Client.create(
                { obj -> onUpdate(obj) },
                { e -> _authNotice.value = "텔레그램 오류: ${e.message ?: "알 수 없음"}" },
                null,
            )
        }.getOrNull()
        if (created == null) {
            _authState.value = AuthState.NotConfigured
            _authNotice.value = "이 기기에서는 텔레그램 기능을 사용할 수 없습니다"
            return
        }
        _authState.value = AuthState.Starting
        client = created
    }

    /**
     * Store new api keys and (re)build the client around them. A live
     * client is closed first — its session belongs to the old keys.
     */
    fun saveApiKeysAndRestart(context: Context, apiId: Int, apiHash: String) {
        appContext = context.applicationContext
        TelegramPrefs.saveApiKeys(context, apiId, apiHash)
        _authNotice.value = null
        val current = client
        if (current == null) {
            ensureClient()
        } else {
            recreateAfterClose = true
            runCatching { current.send(TdApi.Close(), null, null) }
        }
    }

    fun clearNotice() {
        _authNotice.value = null
    }

    /**
     * Restart the auth flow from the phone-number step (e.g. the
     * user mistyped the number). Same close-and-recreate pattern as
     * saveApiKeysAndRestart, but the keys are untouched: the new
     * client re-enters WaitPhoneNumber instead of landing on
     * LoggedOut.
     */
    fun restartAuth() {
        _authNotice.value = null
        val current = client
        if (current == null) {
            ensureClient()
        } else {
            _authState.value = AuthState.Starting
            recreateAfterClose = true
            runCatching { current.send(TdApi.Close(), null, null) }
        }
    }

    // ---------------- authorization steps ----------------

    suspend fun submitPhoneNumber(phone: String) {
        ensureClient()
        val settings = TdApi.PhoneNumberAuthenticationSettings().apply {
            allowFlashCall = false
            allowMissedCall = false
            isCurrentPhoneNumber = false
            hasUnknownPhoneNumber = false
            allowSmsRetrieverApi = false
        }
        call(TdApi.SetAuthenticationPhoneNumber(phone.trim(), settings))
    }

    suspend fun submitCode(code: String) {
        call(TdApi.CheckAuthenticationCode(code.trim()))
    }

    suspend fun submitPassword(password: String) {
        call(TdApi.CheckAuthenticationPassword(password))
    }

    /** Log out of Telegram; the stored api keys are kept. */
    fun logout() {
        val current = client ?: run {
            _authState.value = AuthState.LoggedOut
            return
        }
        recreateAfterClose = false
        if (_authState.value is AuthState.Ready) {
            scope.launch { runCatching { call(TdApi.LogOut()) } }
            // States should flow LoggingOut → Closed through the
            // update handler; if the logout never took effect, close
            // the client outright instead of leaving a live session.
            scope.launch {
                delay(5_000)
                if (client === current && _authState.value is AuthState.Ready) {
                    runCatching { current.send(TdApi.Close(), null, null) }
                }
            }
        } else {
            // Not logged in — there is no session to log out of, just
            // shut the client down (Closed resets the state machine).
            runCatching { current.send(TdApi.Close(), null, null) }
        }
    }

    // ---------------- message resolve ----------------

    /**
     * Resolve a t.me message link through TDLib. Throws
     * [TelegramLoginRequiredException] when there is no session.
     */
    suspend fun resolveMessage(
        url: String,
        onPartialInfo: ((TelegramMessageInfo) -> Unit)? = null,
    ): TelegramMessageInfo {
        if (!isReady) throw TelegramLoginRequiredException()
        val info = call(TdApi.GetMessageLinkInfo(url.trim()))
        val message = info.message
            ?: throw TelegramException("링크에서 메시지를 찾지 못했어요. 삭제됐거나 볼 수 없는 메시지일 수 있습니다")
        val chatTitle = runCatching { call(TdApi.GetChat(info.chatId)).title }
            .getOrNull().orEmpty()
        val (baseCaption, baseAttachments) = attachmentsOf(message)
        if (baseAttachments.isNotEmpty()) {
            onPartialInfo?.invoke(
                TelegramMessageInfo(
                    chatId = info.chatId,
                    messageId = message.id,
                    chatTitle = chatTitle,
                    caption = baseCaption,
                    attachments = baseAttachments,
                )
            )
        }
        val attachments = mutableListOf<TelegramAttachment>()
        attachments += baseAttachments
        var caption = baseCaption
        val album = albumMessages(info.chatId, message)
        for (member in album) {
            if (member.id == message.id) continue
            val (memberCaption, memberAttachments) = attachmentsOf(member)
            if (caption.isEmpty()) caption = memberCaption
            attachments += memberAttachments
        }
        val deduped = attachments.distinctBy { it.fileId }
        if (deduped.isEmpty()) {
            throw TelegramException("이 메시지에는 받을 수 있는 동영상이나 파일이 없어요")
        }
        return TelegramMessageInfo(
            chatId = info.chatId,
            messageId = message.id,
            chatTitle = chatTitle,
            caption = caption,
            attachments = deduped,
        )
    }

    /**
     * All messages of the album [message] belongs to, in post order.
     * A non-album message resolves to itself. History failures fall
     * back to the single message rather than failing the resolve.
     */
    private suspend fun albumMessages(
        chatId: Long,
        message: TdApi.Message,
    ): List<TdApi.Message> {
        val albumId = message.mediaAlbumId
        if (albumId == 0L) return listOf(message)
        val history = runCatching {
            withTimeout(3_000L) {
                call(TdApi.GetChatHistory(chatId, message.id, -9, 19, false))
            }
        }.getOrNull() ?: return listOf(message)
        val siblings = history.messages.orEmpty()
            .filter { it.mediaAlbumId == albumId }
            .sortedBy { it.id }
        return siblings.ifEmpty { listOf(message) }
    }

    /** Caption and downloadable attachments of a single message. */
    private fun attachmentsOf(
        message: TdApi.Message,
    ): Pair<String, List<TelegramAttachment>> {
        val attachments = mutableListOf<TelegramAttachment>()
        var caption = ""
        fun addFile(
            kind: String,
            file: TdApi.File,
            fileName: String,
            mimeType: String,
            meta: String,
        ) {
            val size = if (file.size > 0) file.size else file.expectedSize
            attachments += TelegramAttachment(kind, file.id, fileName, mimeType, size, meta)
        }
        when (val content = message.content) {
            is TdApi.MessageVideo -> {
                caption = content.caption?.text.orEmpty()
                val v = content.video
                addFile(
                    "동영상", v.video,
                    v.fileName.ifEmpty { "video_${message.id}.mp4" },
                    v.mimeType.ifEmpty { "video/mp4" },
                    listOf(
                        if (v.width > 0 && v.height > 0) "${v.width}×${v.height}" else "",
                        if (v.duration > 0) formatDuration(v.duration) else "",
                    ).filter { it.isNotEmpty() }.joinToString(" · "),
                )
            }
            is TdApi.MessageDocument -> {
                caption = content.caption?.text.orEmpty()
                val d = content.document
                addFile("파일", d.document, d.fileName.ifEmpty { "file_${message.id}" }, d.mimeType, "")
            }
            is TdApi.MessageAnimation -> {
                caption = content.caption?.text.orEmpty()
                val a = content.animation
                addFile(
                    "움짤", a.animation,
                    a.fileName.ifEmpty { "animation_${message.id}.mp4" },
                    a.mimeType.ifEmpty { "video/mp4" },
                    if (a.duration > 0) formatDuration(a.duration) else "",
                )
            }
            is TdApi.MessageAudio -> {
                caption = content.caption?.text.orEmpty()
                val a = content.audio
                val label = listOf(a.performer, a.title)
                    .filter { it.isNotEmpty() }.joinToString(" - ")
                addFile(
                    "음악", a.audio,
                    a.fileName.ifEmpty { "audio_${message.id}.mp3" },
                    a.mimeType.ifEmpty { "audio/mpeg" },
                    label,
                )
            }
            is TdApi.MessagePhoto -> {
                caption = content.caption?.text.orEmpty()
                val largest = content.photo.sizes.maxByOrNull { it.photo.size }
                if (largest != null) {
                    addFile(
                        "사진", largest.photo,
                        "photo_${message.id}.jpg", "image/jpeg",
                        "${largest.width}×${largest.height}",
                    )
                }
            }
            else -> Unit
        }
        return caption to attachments
    }

    // ---------------- file download ----------------

    /**
     * Download one file through TDLib, reporting (downloaded, total)
     * byte progress. Returns the completed TdApi.File; its
     * local.path is the downloaded file inside TDLib's files dir.
     * Honors [isCanceled] by cancelling the TDLib download too.
     */
    suspend fun downloadFile(
        fileId: Int,
        isCanceled: () -> Boolean,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): TdApi.File {
        if (!isReady) throw TelegramLoginRequiredException()
        var current = call(TdApi.GetFile(fileId))
        fileStates[fileId] = current
        if (current.local?.isDownloadingCompleted == true &&
            !current.local?.path.isNullOrEmpty()
        ) {
            onProgress(totalOf(current), totalOf(current))
            return current
        }
        current = call(TdApi.DownloadFile(fileId, 32, 0, 0, false))
        fileStates[fileId] = current
        var lastSize = -1L
        var lastGrowthAt = System.currentTimeMillis()
        try {
            while (true) {
                if (isCanceled()) {
                    runCatching { call(TdApi.CancelDownloadFile(fileId, false)) }
                    throw CancellationException("canceled")
                }
                val f = fileStates[fileId] ?: current
                current = f
                val downloaded = f.local?.downloadedSize ?: 0L
                val total = totalOf(f)
                onProgress(downloaded, total)
                if (f.local?.isDownloadingCompleted == true &&
                    !f.local?.path.isNullOrEmpty()
                ) {
                    return f
                }
                if (downloaded != lastSize) {
                    lastSize = downloaded
                    lastGrowthAt = System.currentTimeMillis()
                } else if (System.currentTimeMillis() - lastGrowthAt > STALL_LIMIT_MS) {
                    throw TelegramException("다운로드가 멈췄습니다. 네트워크를 확인하고 다시 시도해 주세요")
                }
                delay(POLL_MS)
            }
        } finally {
            fileStates.remove(fileId)
        }
    }

    /** Drop TDLib's local copy (after a successful export). */
    suspend fun deleteLocalFile(fileId: Int) {
        runCatching { call(TdApi.DeleteFile(fileId)) }
    }

    private fun totalOf(f: TdApi.File): Long =
        if (f.size > 0) f.size else f.expectedSize

    private fun formatDuration(seconds: Int): String =
        "%d:%02d".format(seconds / 60, seconds % 60)

    // ---------------- TDLib plumbing ----------------

    private fun onUpdate(obj: TdApi.Object) {
        when (obj) {
            is TdApi.UpdateAuthorizationState ->
                onAuthorizationState(obj.authorizationState)
            is TdApi.UpdateFile -> fileStates[obj.file.id] = obj.file
            else -> Unit
        }
    }

    private fun onAuthorizationState(state: TdApi.AuthorizationState) {
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> sendParameters()
            is TdApi.AuthorizationStateWaitPhoneNumber ->
                _authState.value = AuthState.WaitPhoneNumber
            is TdApi.AuthorizationStateWaitCode ->
                _authState.value = AuthState.WaitCode(state.codeInfo?.phoneNumber.orEmpty())
            is TdApi.AuthorizationStateWaitPassword ->
                _authState.value = AuthState.WaitPassword(state.passwordHint.orEmpty())
            is TdApi.AuthorizationStateWaitOtherDeviceConfirmation ->
                _authState.value = AuthState.WaitOtherDevice(state.link)
            is TdApi.AuthorizationStateWaitRegistration ->
                _authState.value = AuthState.WaitRegistration
            is TdApi.AuthorizationStateReady -> {
                _authState.value = AuthState.Ready("")
                scope.launch {
                    val name = runCatching {
                        val me = call(TdApi.GetMe())
                        listOf(me.firstName, me.lastName)
                            .filter { it.isNotEmpty() }.joinToString(" ")
                            .ifEmpty { me.phoneNumber }
                    }.getOrNull()
                    if (!name.isNullOrEmpty() &&
                        _authState.value is AuthState.Ready
                    ) {
                        _authState.value = AuthState.Ready(name)
                    }
                }
            }
            is TdApi.AuthorizationStateLoggingOut ->
                _authState.value = AuthState.LoggingOut
            is TdApi.AuthorizationStateClosing -> Unit
            is TdApi.AuthorizationStateClosed -> {
                client = null
                fileStates.clear()
                val ctx = appContext
                if (recreateAfterClose) {
                    recreateAfterClose = false
                    ensureClient()
                } else {
                    _authState.value =
                        if (ctx != null && TelegramPrefs.apiKeys(ctx) != null) {
                            AuthState.LoggedOut
                        } else {
                            AuthState.NotConfigured
                        }
                }
            }
            else -> Unit
        }
    }

    private fun sendParameters() {
        val ctx = appContext ?: return
        val keys = TelegramPrefs.apiKeys(ctx) ?: run {
            _authState.value = AuthState.NotConfigured
            return
        }
        val base = baseDir(ctx)
        val params = TdApi.SetTdlibParameters(
            false,
            File(base, "database").apply { mkdirs() }.absolutePath,
            filesDir(ctx).absolutePath,
            TelegramPrefs.databaseKey(ctx),
            true, true, true, true,
            keys.apiId,
            keys.apiHash,
            Locale.getDefault().language.ifEmpty { "ko" },
            Build.MODEL ?: "Android",
            "Android ${Build.VERSION.RELEASE}",
            "1.0.0",
        )
        client?.send(params, { obj ->
            if (obj is TdApi.Error) {
                _authNotice.value =
                    "텔레그램 파라미터 오류 (${obj.code}): ${obj.message} — 앱 키를 확인해 주세요"
            }
        }, null)
    }

    /**
     * Send one request and await its result. TdApi.Error results
     * become [TelegramException]s carrying Telegram's message.
     */
    private suspend fun <T : TdApi.Object> call(query: TdApi.Function<T>): T =
        suspendCancellableCoroutine { cont ->
            val current = client
            if (current == null) {
                cont.resumeWithException(TelegramLoginRequiredException())
                return@suspendCancellableCoroutine
            }
            current.send(query, { obj ->
                if (!cont.isActive) return@send
                if (obj is TdApi.Error) {
                    runCatching {
                        cont.resumeWithException(
                            TelegramException(obj.message, obj.code),
                        )
                    }
                } else {
                    @Suppress("UNCHECKED_CAST")
                    runCatching { cont.resume(obj as T) }
                }
            }, { e ->
                if (cont.isActive) {
                    runCatching {
                        cont.resumeWithException(
                            TelegramException(e.message ?: "텔레그램 통신 오류"),
                        )
                    }
                }
            })
        }

    private const val POLL_MS = 400L
    private const val STALL_LIMIT_MS = 60_000L
}
