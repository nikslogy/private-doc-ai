package com.privateassistant.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.DocumentsContract
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import com.privateassistant.app.R
import com.privateassistant.core.DocumentId
import com.privateassistant.core.EvidenceValidator
import com.privateassistant.core.PageText
import com.privateassistant.core.RevisionId
import com.privateassistant.core.RevisionRef
import com.privateassistant.core.RevisionText
import com.privateassistant.core.facts.LabelledFieldExtractor
import com.privateassistant.platform.documents.ExtractionMethod
import com.privateassistant.platform.documents.OcrScript
import com.privateassistant.platform.scanner.ScanException
import com.privateassistant.platform.scanner.ScanProcessor
import com.privateassistant.platform.vault.VaultAuthenticationRequiredException
import com.privateassistant.platform.vault.VaultController
import com.privateassistant.platform.vault.VaultDocument
import com.privateassistant.platform.vault.VaultExportException
import com.privateassistant.platform.vault.VaultFolder
import com.privateassistant.platform.vault.VaultFolderException
import com.privateassistant.platform.vault.VaultSourceUnavailableException
import com.privateassistant.platform.tools.DocumentToolExecutor
import com.privateassistant.platform.tools.ToolResult
import com.privateassistant.platform.vault.VaultImportException
import com.privateassistant.platform.vault.VaultImportFailure
import com.privateassistant.platform.vault.VaultIntegrityException
import com.privateassistant.platform.vault.VaultIndexException
import com.privateassistant.platform.vault.VaultIndexState
import com.privateassistant.platform.vault.VaultLockedException
import com.privateassistant.platform.vault.VaultPageState
import com.privateassistant.platform.vault.VaultState
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

enum class AppPage { DOCUMENTS, ASSISTANT, PRIVACY }

/** Encrypted-database folder plus its current document count, in unlocked memory only. */
data class FolderUi(val folder: VaultFolder, val documentCount: Int)

data class VaultUiState(
    val unlocked: Boolean = false,
    val authenticating: Boolean = false,
    val busy: Boolean = false,
    val requiresDeviceSecurity: Boolean = false,
    val documents: List<VaultDocument> = emptyList(),
    val folders: List<VaultFolder> = emptyList(),
    /** Null shows the home overview; otherwise the open folder's documents. */
    val openFolderId: String? = null,
    val query: String = "",
    val searching: Boolean = false,
    val searchFailed: Boolean = false,
    val visibleDocumentIds: List<String>? = null,
    val searchMatches: List<SearchMatchUi> = emptyList(),
    val selectedDocument: VaultDocument? = null,
    val selectedPage: Int? = null,
    val evidence: DocumentEvidenceUi? = null,
    val evidenceLoading: Boolean = false,
    val evidenceFailed: Boolean = false,
    val factsDocument: VaultDocument? = null,
    val facts: DocumentFactsUi? = null,
    val factsLoading: Boolean = false,
    val factsFailed: Boolean = false,
    val modelManagerOpen: Boolean = false,
    val scannerOpen: Boolean = false,
    val indexing: Boolean = false,
    /** Documents still waiting for automatic background text reading. */
    val autoReadRemaining: Int = 0,
    /** In-memory page image of the open document; never persisted. */
    val preview: Bitmap? = null,
    val previewPage: Int = 1,
    val previewLoading: Boolean = false,
    val ocrAvailable: Boolean = false,
    val page: AppPage = AppPage.DOCUMENTS,
    @StringRes val message: Int? = null,
    val importCount: Int? = null,
)

/** Keeps document metadata in memory only while this activity has an unlocked vault. */
@MainThread
class VaultUiModel(
    private val context: Context,
    private val vault: VaultController,
    private val scope: CoroutineScope,
) {
    val models = ModelManagerUiModel(context, scope)
    val assistant = AssistantChatUiModel(context, scope,
        loadSource = { document -> vault.pageEvidence(document.id, document.revisionId) },
        searchSources = { query -> vault.searchDocuments(query).map { it.document } },
        tools = VaultToolHost())
    // Bundled capability is fixed for this installed APK. Never do asset I/O while locking.
    private val ocrAvailable = vault.ocrAvailable
    private val mutableState = MutableStateFlow(VaultUiState(ocrAvailable = ocrAvailable))
    val state = mutableState.asStateFlow()
    private var operation: Job? = null
    private var searchJob: Job? = null
    private var evidenceJob: Job? = null
    private var factsJob: Job? = null
    private var searchGeneration = 0L
    private var evidenceGeneration = 0L
    private var factsGeneration = 0L
    private var session = 0L
    private var pendingImports: List<Uri> = emptyList()
    private var pendingImportFolder: String? = null
    private var pendingExport: VaultDocument? = null
    private var autoReadJob: Job? = null
    private val autoReadAttempted = HashSet<String>()
    private var previewJob: Job? = null
    private var previewGeneration = 0L

    fun beginAuthentication(): Boolean {
        if (mutableState.value.busy || mutableState.value.authenticating) return false
        mutableState.update { it.copy(authenticating = true, requiresDeviceSecurity = false) }
        return true
    }

    fun authenticationFinished() {
        mutableState.update { it.copy(authenticating = false) }
    }

    fun requireDeviceSecurity() {
        mutableState.update { it.copy(requiresDeviceSecurity = true) }
    }

    fun unlockAfterAuthentication() {
        // A queued system callback must not reopen a session after lock, stop, or cancellation.
        if (!mutableState.value.authenticating) return
        runOperation { expectedSession ->
            mutableState.update { it.copy(authenticating = false) }
            vault.unlock()
            requireSession(expectedSession)
            val documents = vault.documents()
            val folders = vault.folders()
            publish(expectedSession) { it.copy(unlocked = true, documents = documents, folders = folders,
                requiresDeviceSecurity = false) }
            models.unlock()
            assistant.unlock(documents)
            // The assistant answers from the user's documents by default once any exist.
            if (documents.isNotEmpty()) assistant.selectAllDocuments()
            if (pendingImports.isNotEmpty()) importPending(expectedSession)
            startAutoRead()
        }
    }

    fun lock() {
        assistant.lock()
        models.lock()
        session++
        operation?.cancel()
        operation = null
        searchGeneration++
        evidenceGeneration++
        factsGeneration++
        searchJob?.cancel()
        searchJob = null
        evidenceJob?.cancel()
        evidenceJob = null
        factsJob?.cancel()
        factsJob = null
        pendingExport = null
        autoReadJob?.cancel(); autoReadJob = null
        autoReadAttempted.clear()
        previewGeneration++
        previewJob?.cancel(); previewJob = null
        // SAF URIs may be retained briefly for an import requested before the background timeout.
        // No document contents or metadata are retained in the locked UI.
        // Clear metadata/evidence before a database close can wait for an in-flight native call.
        mutableState.value = VaultUiState(ocrAvailable = ocrAvailable)
        vault.lock()
    }

    fun openScanner() {
        val state = mutableState.value
        if (!state.unlocked || state.busy || state.page != AppPage.DOCUMENTS ||
            state.selectedDocument != null || state.scannerOpen) return
        mutableState.update { it.copy(scannerOpen = true) }
    }

    fun closeScanner() {
        if (!mutableState.value.busy) mutableState.update { it.copy(scannerOpen = false) }
    }

    /** Camera frames stay in the scanner composition. Only an explicit save creates a file. */
    internal fun saveScan(displayName: String, batch: ScanBatch) {
        val state = mutableState.value
        if (!state.unlocked || !state.scannerOpen || state.busy || batch.pages.isEmpty()) {
            batch.close()
            return
        }
        runOperation { expectedSession ->
            requireSession(expectedSession)
            val pdf = try {
                ScanProcessor.createPdf(batch.pages)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: ScanException) {
                val message = when (failure.reason) {
                    ScanException.Reason.INPUT_LIMIT -> R.string.home_scan_memory
                    ScanException.Reason.OUTPUT_LIMIT -> R.string.home_scan_too_large
                    ScanException.Reason.INVALID_INPUT -> R.string.home_scan_error
                }
                publish(expectedSession) { it.copy(message = message) }
                return@runOperation
            }
            val saved = try {
                requireSession(expectedSession)
                vault.storeScan(pdf, displayName, state.openFolderId)
            } catch (failure: VaultImportException) {
                publish(expectedSession) { it.copy(message = importFailureMessage(failure.reason)) }
                return@runOperation
            } finally {
                pdf.fill(0)
            }
            val duplicate = state.documents.any { it.id == saved.id }
            val documents = vault.documents()
            publish(expectedSession) { it.copy(documents = documents, scannerOpen = false, query = "",
                openFolderId = saved.folderId, message = if (duplicate) R.string.home_scan_duplicate else R.string.home_scan_saved) }
            if (state.documents.isEmpty()) assistant.selectAllDocuments()
            startAutoRead()
        }
        // Also release if a lock cancels this job before its coroutine body runs.
        operation?.invokeOnCompletion { batch.close() } ?: batch.close()
    }

    fun receiveImports(uris: List<Uri>) {
        if (uris.isEmpty()) return
        pendingImports = uris
        pendingImportFolder = mutableState.value.openFolderId
        if (mutableState.value.unlocked) runOperation { importPending(it) }
        else showMessage(R.string.unlock_to_finish_import)
    }

    private suspend fun importPending(expectedSession: Long) {
        requireSession(expectedSession)
        val uris = pendingImports
        val folderId = pendingImportFolder
        pendingImports = emptyList()
        pendingImportFolder = null
        var completed = 0
        val failures = mutableSetOf<VaultImportFailure>()
        for (uri in uris) {
            try {
                val (name, mime) = withContext(Dispatchers.IO) {
                    val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                        ?.take(240)?.takeIf { it.isNotBlank() } ?: context.getString(R.string.untitled_document)
                    name to context.contentResolver.getType(uri)
                }
                requireSession(expectedSession)
                vault.importDocument(uri, mime, name, folderId)
                requireSession(expectedSession)
                completed++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (locked: VaultLockedException) {
                throw locked
            } catch (authentication: VaultAuthenticationRequiredException) {
                throw authentication
            } catch (integrity: VaultIntegrityException) {
                throw integrity
            } catch (failure: VaultImportException) {
                failures += failure.reason
            } catch (_: Exception) {
                failures += VaultImportFailure.READ_FAILED
            }
        }
        val documents = vault.documents()
        val wasEmpty = mutableState.value.documents.isEmpty()
        publish(expectedSession) { it.copy(
            documents = documents,
            importCount = completed.takeIf { count -> count > 0 },
            message = when (failures.size) {
                0 -> null
                1 -> importFailureMessage(failures.single())
                else -> R.string.import_some_failed
            },
        ) }
        if (wasEmpty && documents.isNotEmpty() && !assistant.state.value.allDocuments &&
            assistant.state.value.selectedDocument == null) assistant.selectAllDocuments()
        startAutoRead()
    }

    /**
     * Reads text from scans automatically, one document at a time, after import/unlock. Each
     * document is attempted once per session; failures stay visible and can be retried by hand.
     * Runs only while unlocked and is cancelled by lock. Nothing leaves the device.
     */
    private fun startAutoRead() {
        if (!ocrAvailable || autoReadJob?.isActive == true || !mutableState.value.unlocked) return
        val expectedSession = session
        autoReadJob = scope.launch {
            try {
                while (true) {
                    val pending = mutableState.value.documents.filter {
                        it.indexState == VaultIndexState.NEEDS_OCR && it.id !in autoReadAttempted &&
                            it.mimeType in setOf("application/pdf", "image/jpeg", "image/png")
                    }
                    if (session != expectedSession) return@launch
                    mutableState.update { it.copy(autoReadRemaining = pending.size) }
                    val document = pending.firstOrNull() ?: return@launch
                    autoReadAttempted += document.id
                    try {
                        vault.indexDocument(document.id, OcrScript.LATIN)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        if (handleSessionFailure(expectedSession, failure)) return@launch
                        // A recognition failure preserves the original and previous evidence.
                    }
                    requireSession(expectedSession)
                    assistant.documentTextAdded(document.id)
                    val documents = vault.documents()
                    publish(expectedSession) { state -> state.copy(documents = documents,
                        selectedDocument = state.selectedDocument?.let { open -> documents.firstOrNull { it.id == open.id } ?: open }) }
                    if (mutableState.value.query.isNotBlank()) refreshSearch()
                    mutableState.value.selectedDocument?.takeIf { it.id == document.id }?.let { loadEvidence(it) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!handleSessionFailure(expectedSession, failure)) showMessage(R.string.indexing_failed)
            } finally {
                if (session == expectedSession) mutableState.update { it.copy(autoReadRemaining = 0) }
            }
        }
    }

    fun showPreviewPage(pageNumber: Int) {
        val document = mutableState.value.selectedDocument ?: return
        if (!isCurrentDocument(document) || document.mimeType == "text/plain") return
        val page = pageNumber.coerceIn(1, maxOf(1, document.pageCount))
        val generation = ++previewGeneration
        val expectedSession = session
        previewJob?.cancel()
        mutableState.update { it.copy(previewPage = page, previewLoading = true) }
        previewJob = scope.launch {
            val bitmap = try {
                vault.renderPreview(document.id, document.revisionId, page, PREVIEW_EDGE)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (handleSessionFailure(expectedSession, failure)) return@launch
                null
            }
            if (session == expectedSession && generation == previewGeneration &&
                mutableState.value.selectedDocument?.id == document.id) {
                mutableState.update { it.copy(preview = bitmap, previewLoading = false) }
            }
        }
    }

    fun prepareExport(document: VaultDocument): Boolean {
        if (!isCurrentDocument(document) || mutableState.value.busy || vault.state.value !is VaultState.Unlocked) return false
        pendingExport = document
        return true
    }

    fun cancelExport() { pendingExport = null }

    fun receiveExport(uri: Uri?) {
        val document = pendingExport
        pendingExport = null
        if (uri == null) return
        if (document == null || !mutableState.value.unlocked) {
            scope.launch {
                if (removeExternalOutput(uri)) showMessage(R.string.export_session_expired)
            }
            return
        }
        runOperation { expectedSession ->
            try {
                requireSession(expectedSession)
                withContext(Dispatchers.IO) {
                    val destination = context.contentResolver.openOutputStream(uri, "wt")
                        ?: throw IOException("Unable to open export destination")
                    destination.use { vault.copyOriginalTo(document.id, it) }
                }
                publish(expectedSession) { it.copy(message = R.string.export_complete) }
            } catch (failure: Exception) {
                if (!removeExternalOutput(uri)) {
                    if (failure is CancellationException) throw failure
                } else throw failure
            }
        }
    }

    fun deleteDocument(document: VaultDocument) {
        if (!isCurrentDocument(document)) return
        assistant.invalidateDocument(document.id)
        runOperation { expectedSession ->
            requireSession(expectedSession)
            vault.deleteDocument(document.id)
            val documents = vault.documents()
            closeDocument()
            if (mutableState.value.factsDocument?.id == document.id) clearFactsDocument()
            publish(expectedSession) { it.copy(documents = documents, message = R.string.document_deleted) }
        }
    }

    fun openFolder(folder: VaultFolder?) {
        if (!mutableState.value.unlocked) return
        closeDocument()
        mutableState.update { it.copy(openFolderId = folder?.id, page = AppPage.DOCUMENTS) }
    }

    fun createFolder(name: String, thenMove: VaultDocument? = null) {
        if (name.isBlank()) return
        runOperation { expectedSession ->
            requireSession(expectedSession)
            val folder = vault.createFolder(name)
            if (thenMove != null && isCurrentDocument(thenMove)) vault.moveDocument(thenMove.id, folder.id)
            refreshLibrary(expectedSession, R.string.folder_created)
        }
    }

    fun renameFolder(folder: VaultFolder, name: String) {
        if (name.isBlank()) return
        runOperation { expectedSession ->
            requireSession(expectedSession)
            vault.renameFolder(folder.id, name)
            refreshLibrary(expectedSession, null)
        }
    }

    /** Only the folder is removed; its documents stay in the vault, unfiled. */
    fun deleteFolder(folder: VaultFolder) {
        runOperation { expectedSession ->
            requireSession(expectedSession)
            vault.deleteFolder(folder.id)
            publish(expectedSession) { it.copy(openFolderId = if (it.openFolderId == folder.id) null else it.openFolderId) }
            refreshLibrary(expectedSession, R.string.folder_deleted)
        }
    }

    fun moveDocument(document: VaultDocument, folder: VaultFolder?) {
        if (!isCurrentDocument(document)) return
        runOperation { expectedSession ->
            requireSession(expectedSession)
            vault.moveDocument(document.id, folder?.id)
            refreshLibrary(expectedSession, R.string.document_moved)
        }
    }

    fun renameDocument(document: VaultDocument, name: String) {
        if (!isCurrentDocument(document) || name.isBlank()) return
        runOperation { expectedSession ->
            requireSession(expectedSession)
            vault.renameDocument(document.id, name)
            refreshLibrary(expectedSession, null)
        }
    }

    /** Opens the assistant pinned to this document; the user then types their own question. */
    fun askAbout(document: VaultDocument) {
        if (!isCurrentDocument(document)) return
        setPage(AppPage.ASSISTANT)
        assistant.selectDocument(document)
    }

    /** Opens a chat-offered document only if it is still a current authorized revision. */
    fun openFromChat(document: VaultDocument) {
        val current = mutableState.value.documents.singleOrNull { it.id == document.id && it.revisionId == document.revisionId }
            ?: return
        if (mutableState.value.busy) return
        setPage(AppPage.DOCUMENTS)
        openDocument(current, null)
    }

    private suspend fun refreshLibrary(expectedSession: Long, @StringRes message: Int?) {
        val documents = vault.documents()
        val folders = vault.folders()
        publish(expectedSession) { state ->
            state.copy(documents = documents, folders = folders,
                openFolderId = state.openFolderId?.takeIf { id -> folders.any { it.id == id } },
                selectedDocument = state.selectedDocument?.let { selected -> documents.firstOrNull { it.id == selected.id } },
                message = message ?: state.message)
        }
    }

    /** Runs a user-confirmed local tool. Plaintext stays in memory and is cleared after storing outputs. */
    private inner class VaultToolHost : AssistantToolHost {
        override fun folderName(folderId: String?): String? =
            folderId?.let { id -> mutableState.value.folders.firstOrNull { it.id == id }?.name }

        override suspend fun documentsCreated() {
            val expectedSession = session
            refreshLibrary(expectedSession, null)
        }

        override suspend fun run(request: AssistantToolRequest, cancelled: () -> Boolean): AssistantToolOutcome {
            val expectedSession = session
            val document = request.document
            if (!isCurrentDocument(document)) throw VaultSourceUnavailableException()
            val original = vault.readOriginal(document.id, document.revisionId)
            try {
                requireSession(expectedSession)
                val result = withContext(Dispatchers.Default) {
                    val executor = DocumentToolExecutor(cancelled)
                    when (request.kind) {
                        ToolKind.COMPRESS -> executor.compress(original, document.mimeType, request.targetBytes)
                        ToolKind.TO_IMAGE -> executor.toImages(original, document.mimeType)
                        ToolKind.TO_PDF -> executor.toPdf(original, document.mimeType)
                        ToolKind.PASSPORT_PHOTO -> executor.passportPhoto(original, document.mimeType, request.spec)
                    }
                }
                return when (result) {
                    is ToolResult.AlreadyFits -> AssistantToolOutcome.AlreadyFits(result.bytes)
                    is ToolResult.Unreachable -> AssistantToolOutcome.Unreachable(result.smallestBytes)
                    is ToolResult.Created -> {
                        val stored = ArrayList<VaultDocument>()
                        try {
                            for (output in result.outputs) {
                                if (cancelled()) throw CancellationException("Tool cancelled")
                                requireSession(expectedSession)
                                val name = derivativeName(document.displayName, output.nameSuffix, output.extension)
                                stored += vault.storeDerivative(document, output.bytes, output.mimeType, name)
                            }
                        } finally {
                            result.outputs.forEach { it.bytes.fill(0) }
                        }
                        AssistantToolOutcome.Created(stored, result.faceFound)
                    }
                }
            } finally {
                original.fill(0)
            }
        }
    }

    fun setQuery(query: String) {
        if (!mutableState.value.unlocked) return
        mutableState.update { it.copy(query = query.take(MAX_QUERY_CHARS)) }
        refreshSearch()
    }

    fun setPage(page: AppPage) {
        if (!mutableState.value.unlocked) return
        if (page != AppPage.ASSISTANT) assistant.cancel()
        // Readiness is checked at unlock and after model management. A tab change alone
        // shouldn't reread 347 MB of weights. Generation still acquires a fresh verified lease.
        if (mutableState.value.modelManagerOpen) {
            models.cancel()
            assistant.refreshModel()
        }
        closeDocument()
        mutableState.update { it.copy(page = page, modelManagerOpen = false) }
    }

    fun openModels() {
        if (!mutableState.value.unlocked) return
        assistant.cancel()
        mutableState.update { it.copy(modelManagerOpen = true) }
        models.refresh()
    }
    fun closeModels() {
        models.cancel()
        mutableState.update { it.copy(modelManagerOpen = false) }
        assistant.refreshModel()
    }

    fun viewChatSource(citation: AssistantCitationUi) {
        val chat = assistant.state.value
        if (chat.messages.none { message -> message.citations.any { it === citation } }) return
        val document = mutableState.value.documents.singleOrNull {
            it.id == citation.documentId && it.revisionId == citation.revisionId
        } ?: return
        if (!isCurrentDocument(document) || mutableState.value.busy ||
            citation.pageNumber !in 1..document.pageCount) return
        setPage(AppPage.DOCUMENTS)
        openDocument(document, citation.pageNumber)
    }

    fun openDocument(document: VaultDocument, pageNumber: Int? = null) {
        if (!isCurrentDocument(document) || mutableState.value.busy) return
        mutableState.update { it.copy(selectedDocument = document, selectedPage = pageNumber,
            evidence = null, evidenceFailed = false, preview = null) }
        loadEvidence(document)
        showPreviewPage(pageNumber ?: 1)
    }

    fun closeDocument() {
        evidenceGeneration++
        evidenceJob?.cancel()
        evidenceJob = null
        previewGeneration++
        previewJob?.cancel(); previewJob = null
        mutableState.update { it.copy(selectedDocument = null, selectedPage = null,
            evidence = null, evidenceLoading = false, evidenceFailed = false,
            preview = null, previewLoading = false, previewPage = 1) }
    }

    /** Only a direct source-picker action sets the source; import order never chooses a policy. */
    fun chooseFactsDocument(document: VaultDocument) {
        if (!isCurrentDocument(document) || mutableState.value.busy) return
        clearFactsDocument()
        val currentSession = session
        val generation = factsGeneration
        mutableState.update { it.copy(factsDocument = document, factsLoading = true) }
        factsJob = scope.launch {
            try {
                val pages = vault.pageEvidence(document.id, document.revisionId)
                requireSession(currentSession)
                if (generation != factsGeneration || !isSelectedFactsDocument(document)) return@launch
                val facts = withContext(Dispatchers.Default) {
                    // Stored evidence is checked again against the exact explicit immutable revision.
                    if (pages.any { it.documentId != document.id || it.revisionId != document.revisionId }) {
                        throw VaultIntegrityException()
                    }
                    if (pages.isEmpty()) {
                        DocumentFactsUi(document.revisionId, emptyList(), truncated = false, incomplete = true)
                    } else {
                        val source = RevisionText(RevisionRef(DocumentId(document.id), RevisionId(document.revisionId)),
                            pages.map { PageText(it.pageNumber, it.text) })
                        val extracted = LabelledFieldExtractor().extract(source)
                        currentCoroutineContext().ensureActive()
                        val validator = EvidenceValidator()
                        if (extracted.candidates.any { !validator.validate(it.evidence, source).isValid }) {
                            throw VaultIntegrityException()
                        }
                        DocumentFactsUi(document.revisionId,
                            extracted.candidates.groupBy { it.key }.entries.sortedBy { it.key.ordinal }.map { (key, values) ->
                                FieldGroupUi(key, values.map { field ->
                                    FieldCandidateUi(field.rawValue, field.evidence.pageNumber, field.evidence.quote)
                                }, conflicting = values.map { it.rawValue }.distinct().size > 1)
                            }, extracted.truncated,
                            incomplete = document.indexState != VaultIndexState.INDEXED ||
                                pages.any { it.state != VaultPageState.READY })
                    }
                }
                if (generation != factsGeneration || !isSelectedFactsDocument(document)) return@launch
                publish(currentSession) { it.copy(facts = facts, factsLoading = false) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (session == currentSession && generation == factsGeneration && isSelectedFactsDocument(document)) {
                    if (!handleSessionFailure(currentSession, failure)) mutableState.update {
                        it.copy(facts = null, factsLoading = false, factsFailed = true)
                    }
                }
            }
        }
    }

    fun clearFactsDocument() {
        factsGeneration++
        factsJob?.cancel()
        factsJob = null
        mutableState.update { it.copy(factsDocument = null, facts = null, factsLoading = false, factsFailed = false) }
    }

    fun viewFactSource(pageNumber: Int) {
        val state = mutableState.value
        val document = state.factsDocument ?: return
        val facts = state.facts ?: return
        if (state.busy || !isCurrentDocument(document) || facts.revisionId != document.revisionId ||
            pageNumber !in 1..maxOf(1, document.pageCount)) return
        setPage(AppPage.DOCUMENTS)
        openDocument(document, pageNumber)
    }

    private fun isSelectedFactsDocument(document: VaultDocument): Boolean = mutableState.value.let {
        isCurrentDocument(document) && it.factsDocument?.id == document.id &&
            it.factsDocument?.revisionId == document.revisionId
    }

    /** An OCR script is supplied only by a current user language selection. */
    fun readDocument(document: VaultDocument, script: OcrScript? = null) {
        if (!isCurrentDocument(document)) return
        if (script == null && document.mimeType !in setOf("application/pdf", "text/plain")) return
        if (script != null && (!mutableState.value.ocrAvailable ||
            document.mimeType !in setOf("application/pdf", "image/jpeg", "image/png"))) return
        runOperation { expectedSession ->
            // OCR/native refresh can change evidence even for the same immutable original.
            assistant.invalidateDocument(document.id)
            if (mutableState.value.factsDocument?.id == document.id) clearFactsDocument()
            publish(expectedSession) { it.copy(indexing = true) }
            try {
                vault.indexDocument(document.id, script)
                publish(expectedSession) { it.copy(message = R.string.indexing_finished) }
            } finally {
                // Failure can publish a failed/partial status while retaining earlier source text.
                if (currentCoroutineContext().isActive && session == expectedSession) {
                    assistant.invalidateDocument(document.id)
                    val documents = vault.documents()
                    val updated = documents.firstOrNull { it.id == document.id }
                    publish(expectedSession) { it.copy(documents = documents,
                        selectedDocument = if (it.selectedDocument?.id == document.id) updated else it.selectedDocument) }
                    if (updated != null && mutableState.value.selectedDocument?.id == updated.id) loadEvidence(updated)
                }
            }
        }
    }

    fun cancelReading() {
        if (!mutableState.value.indexing) return
        operation?.cancel()
        showMessage(R.string.indexing_cancel_requested)
    }

    private fun isCurrentDocument(document: VaultDocument): Boolean = mutableState.value.let { state ->
        state.unlocked && state.documents.any { it.id == document.id && it.revisionId == document.revisionId }
    }

    /** A new query invalidates both delayed and already-running database results. */
    private fun refreshSearch() {
        searchGeneration++
        searchJob?.cancel()
        searchJob = null
        val currentSession = session
        val generation = searchGeneration
        val query = mutableState.value.query.trim()
        val metadataMatches = mutableState.value.documents.filter { document ->
            document.displayName.contains(query, ignoreCase = true) ||
                document.mimeType.contains(query, ignoreCase = true)
        }.map { it.id }
        mutableState.update { it.copy(searching = query.isNotEmpty(), searchFailed = false,
            visibleDocumentIds = if (query.isEmpty()) null else metadataMatches, searchMatches = emptyList()) }
        if (query.isEmpty() || !mutableState.value.unlocked) return
        searchJob = scope.launch {
            try {
                delay(SEARCH_DEBOUNCE_MILLIS)
                requireSession(currentSession)
                val results = vault.searchDocuments(query)
                if (generation != searchGeneration) return@launch
                publish(currentSession) { current ->
                    current.copy(searching = false,
                        visibleDocumentIds = (metadataMatches + results.map { it.document.id }).distinct(),
                        searchMatches = results.map { SearchMatchUi(it.document.id, it.pageNumber, it.quote) })
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (session == currentSession && generation == searchGeneration) {
                    if (!handleSessionFailure(currentSession, failure)) mutableState.update {
                        it.copy(searching = false, searchFailed = true, searchMatches = emptyList())
                    }
                }
            }
        }
    }

    private fun loadEvidence(document: VaultDocument) {
        evidenceGeneration++
        evidenceJob?.cancel()
        val currentSession = session
        val generation = evidenceGeneration
        mutableState.update { it.copy(evidenceLoading = true, evidenceFailed = false) }
        evidenceJob = scope.launch {
            try {
                val pages = vault.pageEvidence(document.id, document.revisionId)
                if (generation != evidenceGeneration) return@launch
                val summary = document.indexSummary(pages.count { it.state == VaultPageState.READY && it.text.isNotBlank() })
                val evidence = DocumentEvidenceUi(document.revisionId, summary, pages.map { page ->
                    EvidencePageUi(page.pageNumber, page.text, when (page.method) {
                        ExtractionMethod.UTF8_TEXT -> EvidenceMethodUi.UTF8_TEXT
                        ExtractionMethod.PDF_NATIVE -> EvidenceMethodUi.PDF_NATIVE
                        ExtractionMethod.OCR_LATIN -> EvidenceMethodUi.OCR_LATIN
                        ExtractionMethod.OCR_DEVANAGARI -> EvidenceMethodUi.OCR_DEVANAGARI
                        null -> null
                    }, when (page.state) {
                        VaultPageState.READY -> EvidencePageStatusUi.READY
                        VaultPageState.EMPTY -> EvidencePageStatusUi.EMPTY
                        VaultPageState.NEEDS_OCR -> EvidencePageStatusUi.NEEDS_OCR
                        VaultPageState.FAILED -> EvidencePageStatusUi.FAILED
                    })
                })
                publish(currentSession) { it.copy(evidence = evidence, evidenceLoading = false) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (session == currentSession && generation == evidenceGeneration) {
                    if (!handleSessionFailure(currentSession, failure)) mutableState.update {
                        it.copy(evidence = null, evidenceLoading = false, evidenceFailed = true)
                    }
                }
            }
        }
    }

    private fun handleSessionFailure(expectedSession: Long, failure: Exception): Boolean {
        if (session != expectedSession) return true
        val message = when (failure) {
            is VaultAuthenticationRequiredException, is VaultLockedException -> R.string.session_expired
            is VaultIntegrityException -> R.string.vault_integrity_failed
            else -> return false
        }
        lock()
        showMessage(message)
        return true
    }
    fun showMessage(@StringRes message: Int) { mutableState.update { it.copy(message = message) } }
    fun clearMessage() { mutableState.update { it.copy(message = null, importCount = null) } }

    /** Authenticated streaming may already have written earlier segments before an EOF failure. */
    private suspend fun removeExternalOutput(uri: Uri): Boolean = withContext(NonCancellable) {
        val deleted = withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            runCatching { DocumentsContract.deleteDocument(resolver, uri) }.getOrDefault(false) ||
                runCatching { resolver.delete(uri, null, null) > 0 }.getOrDefault(false)
        }
        // Publish cleanup failure before returning to a potentially cancelled calling context.
        if (!deleted) showMessage(R.string.export_cleanup_failed)
        deleted
    }

    private fun requireSession(expectedSession: Long) {
        if (session != expectedSession || vault.state.value !is VaultState.Unlocked) throw VaultLockedException()
    }

    private fun publish(expectedSession: Long, update: (VaultUiState) -> VaultUiState) {
        requireSession(expectedSession)
        mutableState.update(update)
        if (mutableState.value.unlocked) assistant.setDocuments(mutableState.value.documents)
    }

    private fun runOperation(block: suspend (Long) -> Unit) {
        if (mutableState.value.busy) return
        val currentSession = session
        mutableState.update { it.copy(busy = true) }
        operation = scope.launch {
            try {
                block(currentSession)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: VaultAuthenticationRequiredException) {
                if (session == currentSession) {
                    lock()
                    showMessage(R.string.session_expired)
                }
            } catch (_: VaultLockedException) {
                if (session == currentSession) {
                    lock()
                    showMessage(R.string.session_expired)
                }
            } catch (_: VaultIntegrityException) {
                if (session == currentSession) {
                    lock()
                    showMessage(R.string.vault_integrity_failed)
                }
            } catch (_: VaultExportException) {
                if (session == currentSession) showMessage(R.string.export_failed)
            } catch (_: VaultIndexException) {
                if (session == currentSession) showMessage(R.string.indexing_failed)
            } catch (_: VaultFolderException) {
                if (session == currentSession) showMessage(R.string.folder_name_invalid)
            } catch (_: Exception) {
                if (session == currentSession) showMessage(R.string.vault_operation_failed)
            } finally {
                if (session == currentSession) {
                    mutableState.update { it.copy(busy = false, authenticating = false, indexing = false) }
                    if (mutableState.value.unlocked) refreshSearch()
                }
            }
        }
    }

    companion object {
        private const val MAX_QUERY_CHARS = 256
        private const val SEARCH_DEBOUNCE_MILLIS = 250L
        private const val PREVIEW_EDGE = 1400
    }
}

internal fun derivativeName(original: String, suffix: String, extension: String): String {
    val base = original.substringBeforeLast('.', original).trim().ifBlank { "Document" }.take(180)
    return "$base - $suffix.$extension"
}

internal fun VaultDocument.indexSummary(searchablePages: Int = 0) = IndexSummaryUi(
    status = when (indexState) {
        VaultIndexState.NOT_INDEXED -> IndexStatusUi.NOT_INDEXED
        VaultIndexState.NEEDS_OCR -> IndexStatusUi.NEEDS_OCR
        VaultIndexState.INDEXING -> IndexStatusUi.INDEXING
        VaultIndexState.INDEXED -> IndexStatusUi.READY
        VaultIndexState.PARTIAL -> IndexStatusUi.PARTIAL
        VaultIndexState.FAILED -> IndexStatusUi.FAILED
    },
    pageCount = pageCount,
    searchablePages = searchablePages,
)

/** Failure codes are safe to present; exception messages and causes never become UI text. */
@StringRes
internal fun importFailureMessage(reason: VaultImportFailure): Int = when (reason) {
    VaultImportFailure.UNSUPPORTED_TYPE -> R.string.import_unsupported_type
    VaultImportFailure.TYPE_MISMATCH -> R.string.import_type_mismatch
    VaultImportFailure.TOO_LARGE -> R.string.import_too_large
    VaultImportFailure.TOO_MANY_PAGES -> R.string.import_too_many_pages
    VaultImportFailure.IMAGE_TOO_LARGE -> R.string.import_image_too_large
    VaultImportFailure.INVALID_OR_CORRUPT -> R.string.import_invalid_document
    VaultImportFailure.PASSWORD_REQUIRED -> R.string.import_password_required
    VaultImportFailure.READ_FAILED -> R.string.import_read_failed
    VaultImportFailure.TIMEOUT -> R.string.import_timeout
    VaultImportFailure.TEXT_TOO_LARGE -> R.string.import_text_too_large
    VaultImportFailure.UNKNOWN -> R.string.import_some_failed
}
