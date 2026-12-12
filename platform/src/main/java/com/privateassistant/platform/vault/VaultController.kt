package com.privateassistant.platform.vault

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.system.Os
import androidx.room.Room
import com.google.crypto.tink.StreamingAead
import com.privateassistant.core.DocumentMimeType
import com.privateassistant.core.DocumentId
import com.privateassistant.core.ImportRequest
import com.privateassistant.core.ImportValidator
import com.privateassistant.core.PageText
import com.privateassistant.core.RevisionId
import com.privateassistant.core.RevisionRef
import com.privateassistant.core.RevisionText
import com.privateassistant.core.search.GroundedLexicalSearch
import com.privateassistant.core.search.LiteralSearchQuery
import com.privateassistant.platform.documents.DocumentParseException
import com.privateassistant.platform.documents.MemoryDocumentParser
import com.privateassistant.platform.documents.OfflineDocumentIndexer
import com.privateassistant.platform.documents.OcrScript
import com.privateassistant.platform.documents.ReviewedOcrModels
import com.privateassistant.platform.documents.TesseractOcrEngine
import com.privateassistant.platform.documents.ParseFailure
import com.privateassistant.platform.documents.ParsedDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/**
 * Owns one local vault. Call [unlock] only after successful device authentication. Call [lock]
 * when the UI leaves its permitted foreground session, and never cache returned metadata on disk.
 */
class VaultController(context: Context) {
    private val applicationContext = context.applicationContext
    private val ocrModels = ReviewedOcrModels(applicationContext)
    /** Public model assets are bundled; recognition still verifies every installed byte. */
    val ocrAvailable: Boolean get() = ocrModels.available
    private val directory = File(applicationContext.noBackupFilesDir, "private-vault-v1")
    private val objectDirectory = File(directory, "objects")
    private val stagingDirectory = File(directory, "staging")
    private val sessionMonitor = Any()
    private var epoch = 0L
    @Volatile private var session: Session? = null
    private val mutableState = MutableStateFlow<VaultState>(VaultState.Locked)
    val state: StateFlow<VaultState> = mutableState.asStateFlow()

    private class Session(
        val database: VaultDatabase,
        val streamingAead: StreamingAead,
        val vaultId: String,
    ) {
        val revoked = AtomicBoolean(false)
    }

    suspend fun unlock() = withContext(Dispatchers.IO) {
        operations.withLock {
            synchronized(sessionMonitor) { session }?.let { return@withLock }
            val openingEpoch = synchronized(sessionMonitor) { epoch }
            var openedDatabase: VaultDatabase? = null
            try {
                val secrets = VaultCrypto(applicationContext, directory).open()
                try {
                    System.loadLibrary("sqlcipher")
                    net.zetetic.database.Logger.setTarget(net.zetetic.database.NoopTarget())
                    val factory = SupportOpenHelperFactory(secrets.databaseKey)
                    val database = Room.databaseBuilder(
                        applicationContext,
                        VaultDatabase::class.java,
                        File(directory, "metadata.db").absolutePath,
                    )
                        .openHelperFactory(factory)
                        .addMigrations(VaultDatabase.MIGRATION_1_2, VaultDatabase.MIGRATION_2_3)
                        .setJournalMode(androidx.room.RoomDatabase.JournalMode.TRUNCATE)
                        .addCallback(VaultDatabaseSecurity)
                        .build()
                    openedDatabase = database
                    // Force SQLCipher to consume the passphrase before wiping our byte array.
                    database.openHelper.writableDatabase
                    val newSession = Session(database, secrets.streamingAead, secrets.vaultId)
                    recoverCiphertext(newSession)
                    database.documents().recoverInterruptedIndexing()
                    val count = database.documents().count()
                    currentCoroutineContext().ensureActive()
                    synchronized(sessionMonitor) {
                        if (epoch != openingEpoch) throw VaultLockedException()
                        session = newSession
                        mutableState.value = VaultState.Unlocked(count)
                        openedDatabase = null
                    }
                } finally {
                    secrets.databaseKey.fill(0)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: VaultLockedException) {
                throw failure
            } catch (failure: LinkageError) {
                val safe = VaultException("The encrypted database is unavailable on this device.", failure)
                synchronized(sessionMonitor) {
                    if (epoch == openingEpoch) mutableState.value = VaultState.Error(safe.message.orEmpty())
                }
                throw safe
            } catch (failure: Exception) {
                val safe = if (failure is VaultException) failure else VaultIntegrityException(failure)
                synchronized(sessionMonitor) {
                    if (epoch == openingEpoch) {
                        mutableState.value = VaultState.Error(
                            safe.message ?: "The vault could not be unlocked.",
                            safe is VaultAuthenticationRequiredException,
                        )
                    }
                }
                throw safe
            } finally {
                openedDatabase?.close()
            }
        }
    }

    /** Immediately revokes this controller's session. In-flight copies stop at the next buffer. */
    fun lock() {
        val previous = synchronized(sessionMonitor) {
            epoch += 1
            val old = session
            old?.revoked?.set(true)
            session = null
            mutableState.value = VaultState.Locked
            old
        }
        previous?.database?.close()
    }

    suspend fun documents(): List<VaultDocument> = withContext(Dispatchers.IO) {
        operations.withLock {
            val active = requireSession()
            val documents = active.database.documents().all().map(DocumentEntity::toDocument)
            ensureSession(active)
            documents
        }
    }

    /** Optional revision pin prevents a selected source silently following a future revision. */
    suspend fun pageEvidence(documentId: String, expectedRevisionId: String? = null): List<VaultPageEvidence> = withContext(Dispatchers.IO) {
        operations.withLock {
            val active = requireSession()
            val document = active.database.documents().find(validId(documentId))
                ?: throw VaultIndexException()
            if (expectedRevisionId != null && document.revisionId != validId(expectedRevisionId)) {
                throw VaultSourceUnavailableException()
            }
            val pages = VaultEvidenceStore.read(active.database, document)
            currentCoroutineContext().ensureActive()
            ensureSession(active)
            pages
        }
    }

    /** Literal, local, bounded lexical matches. The returned quote always comes from stored text. */
    suspend fun searchDocuments(query: String): List<VaultSearchResult> = withContext(Dispatchers.IO) {
        operations.withLock {
            val active = requireSession()
            val parsed = try {
                LiteralSearchQuery.parse(query)
            } catch (failure: IllegalArgumentException) {
                throw VaultSearchException(failure)
            }
            val match = parsed.ftsMatch ?: return@withLock emptyList()
            val result = ArrayList<VaultSearchResult>()
            // Fetch IDs first: never materialize hundreds of complete private pages at once.
            val candidates = active.database.evidence().searchIds(match, SEARCH_CANDIDATE_LIMIT)
            for (rowId in candidates) {
                currentCoroutineContext().ensureActive()
                ensureSession(active)
                val page = active.database.evidence().findPage(rowId) ?: throw VaultIntegrityException()
                val document = active.database.documents().find(page.documentId) ?: throw VaultIntegrityException()
                if (page.revisionId != document.revisionId) throw VaultIntegrityException()
                val ref = RevisionRef(DocumentId(document.id), RevisionId(document.revisionId))
                val source = RevisionText(ref, listOf(PageText(page.pageNumber, page.text)))
                val hit = GroundedLexicalSearch.findPage(parsed, source, page.pageNumber) ?: continue
                result += VaultSearchResult(document.toDocument(), hit.pageNumber, hit.startOffset, hit.endOffset, hit.quote)
                if (result.size == SEARCH_RESULT_LIMIT) break
            }
            ensureSession(active)
            result.toList()
        }
    }

    /**
     * Serialize indexers, but let the user search, rename or delete documents during native OCR.
     * Previous evidence stays readable until a complete replacement is ready. No database object
     * is used outside the operations lock. A lock, deletion or revision change revokes publication.
     */
    suspend fun indexDocument(documentId: String, script: OcrScript? = null) {
        val active = requireSession()
        withContext(Dispatchers.IO) {
            indexing.withLock {
                val (document, previous, bytes) = operations.withLock {
                    ensureSession(active)
                    val row = active.database.documents().find(validId(documentId)) ?: throw VaultIndexException()
                    val pages = VaultEvidenceStore.read(active.database, row)
                    Triple(row, pages, readOriginal(active, row))
                }
                try {
                    val indexingContext = currentCoroutineContext()
                    val revoked = active.revoked
                    val engine = if (script == null) null else TesseractOcrEngine(
                        modelDirectory = ocrModels::directory,
                        cancellationRequested = { !indexingContext.isActive || revoked.get() },
                    )
                    val result = OfflineDocumentIndexer(ocrEngine = engine).index(document.mimeType, bytes, script)
                    indexingContext.ensureActive()
                    ensureSession(active)
                    val pages = VaultEvidenceStore.indexed(document, result, previous)
                    val terms = VaultEvidenceStore.prepareTerms(pages)
                    operations.withLock {
                        commit(active, indexingContext) {
                            val current = active.database.documents().find(document.id)
                            if (current?.revisionId != document.revisionId) throw VaultSourceUnavailableException()
                            VaultEvidenceStore.replace(active.database, current, pages, terms)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: VaultException) {
                    throw failure
                } catch (failure: Exception) {
                    markIndexFailure(active, document, previous)
                    throw VaultIndexException(failure)
                } catch (failure: LinkageError) {
                    markIndexFailure(active, document, previous)
                    throw VaultIndexException(failure)
                } finally {
                    bytes.fill(0)
                }
            }
        }
    }

    private suspend fun markIndexFailure(active: Session, document: DocumentEntity, previous: List<VaultPageEvidence>) {
        operations.withLock {
            commit(active, currentCoroutineContext()) {
                val current = active.database.documents().find(document.id)
                if (current?.revisionId == document.revisionId) {
                    val state = if (previous.any { it.text.isNotBlank() }) VaultIndexState.PARTIAL else VaultIndexState.FAILED
                    active.database.documents().updateIndex(document.id, document.pageCount, state.name)
                }
            }
        }
    }

    /**
     * Streams directly from the provider into authenticated ciphertext. The original URI is neither
     * persisted nor granted durable permission. Same-content imports return the existing document.
     */
    suspend fun importDocument(uri: Uri, mimeType: String?, displayName: String, folderId: String? = null): VaultDocument =
        importStream(mimeType, displayName, folderId, parentDocumentId = null) {
            applicationContext.contentResolver.openInputStream(uri)
        }

    /** The first saved copy of a camera scan is an immutable original. Caller clears [pdf]. */
    suspend fun storeScan(pdf: ByteArray, displayName: String, folderId: String?): VaultDocument {
        require(pdf.isNotEmpty())
        return importStream("application/pdf", displayName, folderId, parentDocumentId = null) { ByteArrayInputStream(pdf) }
    }

    /**
     * Stores an app-created derivative (for example a compressed copy) as a new immutable document.
     * The caller owns [bytes] and should clear them afterwards. The parent original is not modified.
     */
    suspend fun storeDerivative(parent: VaultDocument, bytes: ByteArray, mimeType: String, displayName: String): VaultDocument {
        require(bytes.isNotEmpty())
        return importStream(mimeType, displayName, parent.folderId, parent.id) { ByteArrayInputStream(bytes) }
    }

    private suspend fun importStream(
        mimeType: String?,
        displayName: String,
        folderId: String?,
        parentDocumentId: String?,
        openInput: () -> InputStream?,
    ): VaultDocument =
        withContext(Dispatchers.IO) {
            operations.withLock {
                val active = requireSession()
                val folder = folderId?.let { id -> active.database.folders().find(validId(id))?.id }
                val parent = parentDocumentId?.let { id -> active.database.documents().find(validId(id))?.id }
                val normalizedMime = DocumentMimeType.fromWireValue(mimeType)
                    ?: throw VaultImportException("Choose a PDF, JPEG, PNG, or UTF-8 text document.", reason = VaultImportFailure.UNSUPPORTED_TYPE)
                val safeName = sanitizeName(displayName)
                val documentId = UUID.randomUUID().toString()
                val revisionId = UUID.randomUUID().toString()
                val staging = File(stagingDirectory, "$revisionId.part")
                val destination = objectFile(revisionId)
                var published = false
                var committed = false
                try {
                    val digest = MessageDigest.getInstance("SHA-256")
                    var size = 0L
                    val buffer = ByteArray(BUFFER_SIZE)
                    try {
                        val input = openInput()
                            ?: throw VaultImportException("The selected document could not be opened.", reason = VaultImportFailure.READ_FAILED)
                        input.use { source ->
                            FileOutputStream(staging).use { file ->
                                val keepOpen = object : FilterOutputStream(file) {
                                    override fun write(bytes: ByteArray, offset: Int, length: Int) {
                                        file.write(bytes, offset, length)
                                    }
                                    override fun close() { flush() }
                                }
                                active.streamingAead.newEncryptingStream(
                                    keepOpen,
                                    VaultCrypto.objectAad(active.vaultId, documentId, revisionId),
                                ).use { encrypted ->
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        ensureSession(active)
                                        val count = source.read(buffer)
                                        if (count == -1) break
                                        if (count == 0) continue
                                        size += count
                                        if (size > MAX_DOCUMENT_BYTES) {
                                            throw VaultImportException("Choose a document no larger than 25 MiB.", reason = VaultImportFailure.TOO_LARGE)
                                        }
                                        digest.update(buffer, 0, count)
                                        encrypted.write(buffer, 0, count)
                                    }
                                }
                                file.fd.sync()
                            }
                        }
                    } finally {
                        buffer.fill(0)
                    }
                    ensureSession(active)
                    val validation = ImportValidator().validate(ImportRequest(safeName, normalizedMime.wireValue, size))
                    if (!validation.isValid) throw VaultImportException(validation.issues.first().message, reason = VaultImportFailure.INVALID_OR_CORRUPT)
                    val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
                    active.database.documents().findDigest(sha256)?.let { duplicate ->
                        ensureSession(active)
                        return@withLock duplicate.toDocument()
                    }
                    val parsed = validateStagedOriginal(active, staging, documentId, revisionId, normalizedMime.wireValue, size)
                    val entity = DocumentEntity(
                        id = documentId,
                        displayName = safeName,
                        mimeType = normalizedMime.wireValue,
                        sizeBytes = size,
                        importedAtEpochMillis = System.currentTimeMillis(),
                        sha256 = sha256,
                        revisionId = revisionId,
                        pageCount = parsed.pageCount,
                        folderId = folder,
                        parentDocumentId = parent,
                    )
                    val pages = VaultEvidenceStore.parsed(entity, parsed)
                    val terms = VaultEvidenceStore.prepareTerms(pages)
                    val indexedEntity = entity.copy(indexState = VaultEvidenceStore.indexState(pages).name)
                    // Durable ciphertext must precede the metadata commit. A crash here leaves an
                    // encrypted orphan, never a visible row pointing at an incomplete document.
                    Os.rename(staging.absolutePath, destination.absolutePath)
                    published = true
                    DurableFiles.syncDirectory(objectDirectory)
                    ensureSession(active)
                    commit(active, currentCoroutineContext()) {
                        active.database.documents().insert(indexedEntity)
                        VaultEvidenceStore.replace(active.database, indexedEntity, pages, terms)
                    }
                    committed = true
                    refreshState(active)
                    indexedEntity.toDocument()
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: VaultException) {
                    throw failure
                } catch (failure: Exception) {
                    if (session !== active) throw VaultLockedException()
                    throw VaultImportException("The document could not be imported. Please try again.", failure, VaultImportFailure.READ_FAILED)
                } finally {
                    staging.delete()
                    // Do not remove a committed object if lock/cancellation follows the transaction.
                    if (published && !committed) destination.delete()
                }
            }
        }

    /**
     * Explicit export only. The caller owns and closes [destination]. Complete authentication is
     * checked at EOF. A failed/tampered export must be deleted by the caller, since earlier segments
     * may already have been written to its external destination.
     */
    suspend fun copyOriginalTo(id: String, destination: OutputStream) = withContext(Dispatchers.IO) {
        operations.withLock {
            val active = requireSession()
            val entity = active.database.documents().find(validId(id))
                ?: throw VaultImportException("This document no longer exists.")
            val buffer = ByteArray(BUFFER_SIZE)
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            try {
                objectFile(entity.revisionId).inputStream().use { source ->
                    active.streamingAead.newDecryptingStream(
                        source,
                        VaultCrypto.objectAad(active.vaultId, entity.id, entity.revisionId),
                    ).use { decrypted ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            ensureSession(active)
                            val count = decrypted.read(buffer)
                            if (count == -1) break
                            if (count == 0) continue
                            size += count
                            if (size > entity.sizeBytes) throw VaultIntegrityException()
                            digest.update(buffer, 0, count)
                            try {
                                destination.write(buffer, 0, count)
                            } catch (failure: IOException) {
                                throw VaultExportException(failure)
                            }
                        }
                    }
                }
                ensureSession(active)
                val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
                if (size != entity.sizeBytes || actualHash != entity.sha256) throw VaultIntegrityException()
                try {
                    destination.flush()
                } catch (failure: IOException) {
                    throw VaultExportException(failure)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: VaultException) {
                throw failure
            } catch (failure: IOException) {
                if (session !== active) throw VaultLockedException()
                throw VaultIntegrityException(failure)
            } catch (failure: GeneralSecurityException) {
                if (session !== active) throw VaultLockedException()
                throw VaultIntegrityException(failure)
            } finally {
                buffer.fill(0)
            }
        }
    }

    suspend fun deleteDocument(id: String) = withContext(Dispatchers.IO) {
        operations.withLock {
            val active = requireSession()
            val validatedId = validId(id)
            val entity = active.database.documents().find(validatedId) ?: return@withLock
            val original = objectFile(entity.revisionId)
            ensureSession(active)
            // Commit the removal before unlinking ciphertext. Recovery cleans an interrupted unlink.
            commit(active, currentCoroutineContext()) {
                active.database.documents().detachChildren(validatedId)
                active.database.evidence().deleteSearch(validatedId)
                // Foreign-key cascades remove page evidence and source geometry in this transaction.
                active.database.documents().delete(validatedId)
            }
            original.delete()
            DurableFiles.syncDirectory(objectDirectory)
            refreshState(active)
        }
    }

    suspend fun folders(): List<VaultFolder> = withContext(Dispatchers.IO) {
        operations.withLock {
            val active = requireSession()
            val folders = active.database.folders().all().map(FolderEntity::toFolder)
            ensureSession(active)
            folders
        }
    }

    suspend fun createFolder(name: String): VaultFolder = withContext(Dispatchers.IO) {
        operations.withLock {
            val active = requireSession()
            if (active.database.folders().count() >= MAX_FOLDERS) throw VaultFolderException()
            val entity = FolderEntity(UUID.randomUUID().toString(), folderName(name), System.currentTimeMillis())
            commit(active, currentCoroutineContext()) { active.database.folders().insert(entity) }
            entity.toFolder()
        }
    }

    suspend fun renameFolder(id: String, name: String) = withContext(Dispatchers.IO) {
        operations.withLock {
            val active = requireSession()
            val folder = active.database.folders().find(validId(id)) ?: throw VaultFolderException()
            commit(active, currentCoroutineContext()) { active.database.folders().rename(folder.id, folderName(name)) }
        }
    }

    /** Removes only the folder. Its documents remain in the vault, unfiled. */
    suspend fun deleteFolder(id: String) = withContext(Dispatchers.IO) {
        operations.withLock {
            val active = requireSession()
            val folder = active.database.folders().find(validId(id)) ?: return@withLock
            commit(active, currentCoroutineContext()) {
                active.database.documents().unfile(folder.id)
                active.database.folders().delete(folder.id)
            }
        }
    }

    /** A null folder moves the document back to the unfiled list. */
    suspend fun moveDocument(documentId: String, folderId: String?) = withContext(Dispatchers.IO) {
        operations.withLock {
            val active = requireSession()
            val document = active.database.documents().find(validId(documentId)) ?: throw VaultSourceUnavailableException()
            val folder = folderId?.let { active.database.folders().find(validId(it)) ?: throw VaultFolderException() }
            commit(active, currentCoroutineContext()) { active.database.documents().move(document.id, folder?.id) }
        }
    }

    suspend fun renameDocument(documentId: String, name: String) = withContext(Dispatchers.IO) {
        operations.withLock {
            val active = requireSession()
            val document = active.database.documents().find(validId(documentId)) ?: throw VaultSourceUnavailableException()
            commit(active, currentCoroutineContext()) { active.database.documents().rename(document.id, sanitizeName(name)) }
        }
    }

    /**
     * Authenticated plaintext of one pinned revision for an explicit, user-confirmed local tool.
     * The caller must clear the returned array in finally and must not write it to disk.
     */
    suspend fun readOriginal(documentId: String, expectedRevisionId: String): ByteArray = withContext(Dispatchers.IO) {
        operations.withLock {
            val active = requireSession()
            val document = active.database.documents().find(validId(documentId)) ?: throw VaultSourceUnavailableException()
            if (document.revisionId != validId(expectedRevisionId)) throw VaultSourceUnavailableException()
            readOriginal(active, document)
        }
    }

    /**
     * Renders one page of a pinned revision into memory for on-screen preview only. The bitmap is
     * never written to disk; the caller keeps it in unlocked UI memory and drops it on lock.
     */
    suspend fun renderPreview(documentId: String, expectedRevisionId: String, pageNumber: Int, longestEdge: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            val (mime, bytes) = operations.withLock {
                val active = requireSession()
                val document = active.database.documents().find(validId(documentId)) ?: throw VaultSourceUnavailableException()
                if (document.revisionId != validId(expectedRevisionId)) throw VaultSourceUnavailableException()
                if (document.mimeType == "text/plain") return@withContext null
                document.mimeType to readOriginal(active, document)
            }
            try {
                val parser = MemoryDocumentParser()
                val edge = longestEdge.coerceIn(256, 2048)
                if (mime == "application/pdf") {
                    parser.withRenderedPdfPage(bytes, pageNumber, edge) { it.copy(Bitmap.Config.ARGB_8888, false) }
                } else {
                    parser.withDecodedImage(bytes, mime) { bitmap, _ ->
                        val scale = minOf(1f, edge.toFloat() / maxOf(bitmap.width, bitmap.height))
                        Bitmap.createScaledBitmap(bitmap, maxOf(1, (bitmap.width * scale).toInt()),
                            maxOf(1, (bitmap.height * scale).toInt()), true).let {
                            if (it === bitmap) bitmap.copy(Bitmap.Config.ARGB_8888, false) else it
                        }
                    }
                }
            } catch (failure: DocumentParseException) {
                throw VaultIndexException(failure)
            } finally {
                bytes.fill(0)
            }
        }

    private fun folderName(name: String): String {
        val clean = name.filterNot { it.isISOControl() || it == '/' || it == '\\' }.trim().take(MAX_FOLDER_NAME)
        if (clean.isBlank()) throw VaultFolderException()
        return clean
    }

    private fun requireSession(): Session = session ?: throw VaultLockedException()

    /** Authenticate EOF, byte count and digest before handing an original to any parser. */
    private suspend fun readOriginal(active: Session, document: DocumentEntity): ByteArray {
        if (document.sizeBytes !in 1..MAX_DOCUMENT_BYTES) throw VaultIntegrityException()
        val plaintext = ByteArray(document.sizeBytes.toInt())
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            objectFile(document.revisionId).inputStream().use { source ->
                active.streamingAead.newDecryptingStream(
                    source, VaultCrypto.objectAad(active.vaultId, document.id, document.revisionId),
                ).use { clear ->
                    var offset = 0
                    while (offset < plaintext.size) {
                        currentCoroutineContext().ensureActive()
                        ensureSession(active)
                        val count = clear.read(plaintext, offset, minOf(BUFFER_SIZE, plaintext.size - offset))
                        if (count == -1) throw VaultIntegrityException()
                        if (count == 0) continue
                        digest.update(plaintext, offset, count)
                        offset += count
                    }
                    if (clear.read() != -1) throw VaultIntegrityException()
                }
            }
            currentCoroutineContext().ensureActive()
            ensureSession(active)
            if (digest.digest().joinToString("") { "%02x".format(it) } != document.sha256) throw VaultIntegrityException()
            return plaintext
        } catch (failure: Throwable) {
            plaintext.fill(0)
            // Streaming AEAD reports authentication failure as IOException.
            if (failure is IOException || failure is GeneralSecurityException) {
                ensureSession(active)
                throw VaultIntegrityException(failure)
            }
            throw failure
        }
    }

    private fun ensureSession(expected: Session) {
        if (session !== expected) throw VaultLockedException()
    }

    /** Lock cannot close the database or advance the session inside a publication transaction. */
    private fun commit(active: Session, context: CoroutineContext, block: () -> Unit) {
        synchronized(sessionMonitor) {
            ensureSession(active)
            active.database.runInTransaction {
                context.ensureActive()
                block()
                context.ensureActive()
                ensureSession(active)
            }
        }
    }

    private fun refreshState(active: Session) {
        val count = active.database.documents().count()
        synchronized(sessionMonitor) {
            if (session === active) mutableState.value = VaultState.Unlocked(count)
        }
    }

    private fun recoverCiphertext(active: Session) {
        check(objectDirectory.exists() || objectDirectory.mkdirs())
        check(stagingDirectory.exists() || stagingDirectory.mkdirs())
        DurableFiles.syncDirectory(directory)
        // Authenticate and validate the complete index before deciding which ciphertext is orphaned.
        val expected = active.database.documents().all().map {
            validId(it.id)
            "${validId(it.revisionId)}.blob"
        }.toSet()
        if (expected.any { !File(objectDirectory, it).isFile }) throw VaultIntegrityException()
        stagingDirectory.listFiles().orEmpty().forEach { file ->
            if (STAGING_NAME.matches(file.name) && file.isFile) file.delete()
        }
        objectDirectory.listFiles().orEmpty().forEach { file ->
            if (OBJECT_NAME.matches(file.name) && file.name !in expected && file.isFile) file.delete()
        }
        directory.listFiles().orEmpty().forEach { file ->
            if (file.name.startsWith(".atomic-") && file.isFile) file.delete()
        }
    }

    private suspend fun validateStagedOriginal(
        active: Session,
        staging: File,
        documentId: String,
        revisionId: String,
        mimeType: String,
        size: Long,
    ): ParsedDocument {
        require(size in 1..MAX_DOCUMENT_BYTES)
        val plaintext = ByteArray(size.toInt())
        try {
            staging.inputStream().use { source ->
                active.streamingAead.newDecryptingStream(
                    source,
                    VaultCrypto.objectAad(active.vaultId, documentId, revisionId),
                ).use { clear ->
                    var offset = 0
                    while (offset < plaintext.size) {
                        currentCoroutineContext().ensureActive()
                        ensureSession(active)
                        val count = clear.read(plaintext, offset, minOf(BUFFER_SIZE, plaintext.size - offset))
                        if (count == -1) throw VaultIntegrityException()
                        offset += count
                    }
                    if (clear.read() != -1) throw VaultIntegrityException()
                }
            }
            currentCoroutineContext().ensureActive()
            ensureSession(active)
            // Enforces real PDF/page and image/pixel bounds without a plaintext parser file.
            val parsed = MemoryDocumentParser().parse(mimeType, plaintext)
            currentCoroutineContext().ensureActive()
            ensureSession(active)
            return parsed
        } catch (failure: DocumentParseException) {
            val (message, reason) = when (failure.failure) {
                ParseFailure.PAGE_LIMIT -> "Choose a PDF with no more than 50 pages." to VaultImportFailure.TOO_MANY_PAGES
                ParseFailure.PIXEL_LIMIT -> "Choose an image no larger than 20 megapixels." to VaultImportFailure.IMAGE_TOO_LARGE
                ParseFailure.BYTE_LIMIT -> "Choose a document no larger than 25 MiB." to VaultImportFailure.TOO_LARGE
                ParseFailure.TEXT_LIMIT -> "The document contains more text than this version can safely process." to VaultImportFailure.TEXT_TOO_LARGE
                ParseFailure.TIME_LIMIT -> "The document took too long to validate." to VaultImportFailure.TIMEOUT
                ParseFailure.UNSUPPORTED_TYPE -> "Choose a PDF, JPEG, PNG, or UTF-8 text document." to VaultImportFailure.UNSUPPORTED_TYPE
                ParseFailure.INVALID_INPUT -> "The document is damaged or does not match its file type." to VaultImportFailure.INVALID_OR_CORRUPT
                ParseFailure.PASSWORD_REQUIRED -> "Password-protected PDFs are not supported by this version." to VaultImportFailure.PASSWORD_REQUIRED
                ParseFailure.CORRUPT_PDF -> "The PDF is damaged and could not be opened." to VaultImportFailure.INVALID_OR_CORRUPT
            }
            throw VaultImportException(message, failure, reason)
        } catch (failure: LinkageError) {
            throw VaultImportException("The PDF validator is unavailable on this device.", failure)
        } finally {
            plaintext.fill(0)
        }
    }

    private fun objectFile(id: String) = File(objectDirectory, "${validId(id)}.blob")

    private fun validId(id: String): String {
        if (!UUID_NAME.matches(id)) throw VaultIntegrityException()
        return id
    }

    private fun sanitizeName(name: String): String = name
        .filterNot { it.isISOControl() || it == '/' || it == '\\' }
        .trim()
        .take(240)
        .ifBlank { "Untitled document" }

    companion object {
        // A second activity/controller must not recover files while another is publishing them.
        // All application components currently run in one Android process.
        private val operations = Mutex()
        // Acquire this before operations, never while already holding operations.
        private val indexing = Mutex()
        const val MAX_DOCUMENT_BYTES = 25L * 1024L * 1024L
        const val MAX_FOLDERS = 200
        const val MAX_FOLDER_NAME = 60
        private const val BUFFER_SIZE = 64 * 1024
        /** Deterministic limits, not a claim of exhaustive retrieval or semantic relevance. */
        private const val SEARCH_CANDIDATE_LIMIT = 200
        private const val SEARCH_RESULT_LIMIT = 50
        private val UUID_NAME = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val OBJECT_NAME = Regex("${UUID_NAME.pattern}\\.blob")
        private val STAGING_NAME = Regex("${UUID_NAME.pattern}\\.part")
    }
}
