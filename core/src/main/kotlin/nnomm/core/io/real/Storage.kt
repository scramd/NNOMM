package nnomm.core.io.real

import java.nio.file.*
import java.util.zip.ZipFile
import kotlin.io.path.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.*
import kotlinx.serialization.builtins.serializer
import nnomm.core.io.*
import nnomm.core.model.*
import nnomm.core.rules.compareVersions

internal suspend fun unpack(file: Path, target: Path) {
    Files.createDirectories(target)
    var total = 0L
    fun budget(count: Int) {
        total += count
        require(total <= 2L * 1024 * 1024 * 1024) { "Archive exceeds the 2 GiB extraction limit." }
    }
    val magic = Files.newInputStream(file).use { it.readNBytes(6) }
    val format =
        when {
            magic.take(2) == listOf(0x50.toByte(), 0x4b.toByte()) -> "zip"
            magic.take(2) == listOf(0x1f.toByte(), 0x8b.toByte()) -> "tar.gz"
            magic.contentEquals(
                byteArrayOf(0x37, 0x7a, 0xbc.toByte(), 0xaf.toByte(), 0x27, 0x1c)
            ) -> "7z"
            magic.take(2) == listOf(0x4d.toByte(), 0x5a.toByte()) -> "dll"
            file.extension.lowercase() == "nobp" -> file.extension.lowercase()
            else -> error("Unsupported or invalid mod file: ${file.fileName}")
        }
    if (format == "dll") {
        val header = Files.newInputStream(file).use { it.readNBytes(64) }
        require(header.size == 64) { "This DLL is not a PE file." }
        val offset =
            java.nio.ByteBuffer.wrap(header, 60, 4)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .int
                .toLong() and 0xffffffffL
        require(offset >= 64 && offset + 24 <= Files.size(file)) { "This DLL is not a PE file." }
        java.nio.channels.FileChannel.open(file).use { channel ->
            val signature = java.nio.ByteBuffer.allocate(4)
            channel.read(signature, offset)
            require(signature.array().contentEquals(byteArrayOf(80, 69, 0, 0))) {
                "This DLL is not a PE file."
            }
        }
    }
    val aliases = mutableSetOf<String>()
    val pathAliases = mutableMapOf<String, String>()
    fun destination(name: String): Path {
        require(aliases.add(name.trimEnd('/').lowercase())) { "Duplicate archive path: $name" }
        var prefix = ""
        name.trimEnd('/').split('/').forEach { part ->
            prefix = if (prefix.isEmpty()) part else "$prefix/$part"
            val previous = pathAliases.putIfAbsent(prefix.lowercase(), prefix)
            require(previous == null || previous == prefix) { "Case-alias archive path: $name" }
        }
        return safe(target, name)
    }
    when (format) {
        "zip",
        "nommpack" ->
            ZipFile(file.toFile()).use { zip ->
                val entries = zip.entries().asSequence().toList()
                require(entries.size <= 100_000 && entries.any { !it.isDirectory }) {
                    "Empty or oversized archive"
                }
                for (entry in entries) {
                    currentCoroutineContext().ensureActive()
                    val dest = destination(entry.name.replace('\\', '/'))
                    if (entry.isDirectory) Files.createDirectories(dest)
                    else {
                        Files.createDirectories(dest.parent)
                        zip.getInputStream(entry).use { input ->
                            Files.newOutputStream(dest, StandardOpenOption.CREATE_NEW).use { out ->
                                val buffer = ByteArray(65536)
                                while (true) {
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    currentCoroutineContext().ensureActive()
                                    budget(n)
                                    out.write(buffer, 0, n)
                                }
                            }
                        }
                    }
                }
            }
        "tar.gz" -> {
            org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream.builder()
                .setPath(file)
                .get()
                .use { gzip ->
                    org.apache.commons.compress.archivers.tar.TarArchiveInputStream(gzip).use { tar
                        ->
                        var count = 0
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val entry = tar.nextEntry ?: break
                            require(++count <= 100_000 && !entry.isSymbolicLink && !entry.isLink) {
                                "Unsafe TAR entry"
                            }
                            val dest = destination(entry.name.trimEnd('/'))
                            if (entry.isDirectory) Files.createDirectories(dest)
                            else {
                                require(entry.isFile) { "Unsupported TAR entry" }
                                Files.createDirectories(dest.parent)
                                Files.newOutputStream(dest, StandardOpenOption.CREATE_NEW).use { out
                                    ->
                                    val buffer = ByteArray(65536)
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val n = tar.read(buffer)
                                        if (n < 0) break
                                        budget(n)
                                        out.write(buffer, 0, n)
                                    }
                                }
                            }
                        }
                        require(count > 0) { "Empty TAR archive" }
                    }
                }
        }
        "7z" -> unpackSevenZip(file, ::destination, ::budget)
        "dll",
        "nobp" -> Files.copy(file, safe(target, file.fileName.toString()))
        else -> error("Unsupported mod file: ${file.fileName}")
    }
}

@kotlinx.serialization.Serializable
internal data class PayloadProvenance(
    val origin: PayloadOrigin = PayloadOrigin.UNKNOWN,
    val artifactHash: String? = null,
    val payloadHashes: Map<String, String> = emptyMap(),
)

internal fun localModId(input: Path, hash: String): String =
    "local-" +
        input.nameWithoutExtension.lowercase().replace(Regex("[^a-z0-9_-]"), "-") +
        "-" +
        hash.take(8)

class RealModStore
internal constructor(
    val home: Path,
    private val catalogStorePath: String?,
    /** Milliseconds, for Undo protection only. Recovery copies compare with file times. */
    private val undoClock: () -> Long,
    private val catalog: () -> List<CatalogMod>,
) : ModStore {
    constructor(
        home: Path,
        catalogStorePath: String? = null,
        catalog: () -> List<CatalogMod> = { emptyList() },
    ) : this(home, catalogStorePath, System::currentTimeMillis, catalog)

    private val mutex = Mutex()
    private var storeRoot =
        Path.of(catalogStorePath?.takeIf { it.isNotBlank() } ?: home.resolve("mods").toString())

    init {
        recoverTransactions(home.resolve("transactions"), homeOnly = true, notice = {})
    }

    private fun provenance(id: String, version: String) =
        JsonFile(
            home.resolve("provenance/${component(id)}/${component(version)}.json"),
            PayloadProvenance.serializer(),
        )

    private fun registryPayload(id: String, version: String) =
        JsonFile(
            home.resolve("registry-payloads/${component(id)}/${component(version)}.json"),
            PayloadProvenance.serializer(),
        )

    private fun clearable(id: String, version: String, scan: Job): Boolean {
        val record = provenance(id, version).read() ?: return false
        val verified =
            when (record.origin) {
                PayloadOrigin.REGISTRY_DOWNLOAD -> record
                PayloadOrigin.TAKEOVER -> registryPayload(id, version).read() ?: return false
                else -> return false
            }
        return verified.artifactHash != null &&
            verified.payloadHashes.isNotEmpty() &&
            hashPayload(version(id, version), scan) == verified.payloadHashes
    }

    private val undoUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    internal fun generation(id: String, version: String) =
        home.resolve("generations/${component(id)}-${component(version)}").let {
            if (it.exists()) it.readText() else ""
        }

    internal fun versionForGeneration(id: String, saved: String): String? {
        val stamp = saved.substringAfterLast('|')
        if (stamp.isBlank()) return null
        val versions = safe(storeRoot, component(id))
        if (!versions.isDirectory()) return null
        return Files.list(versions).use { paths ->
            paths
                .filter { it.isDirectory() && generation(id, it.name) == stamp }
                .toList()
                .singleOrNull()
                ?.name
        }
    }

    internal fun hashes(id: String, version: String): Map<String, String> {
        val file =
            JsonFile(
                home.resolve("hashes/${component(id)}/${component(version)}.json"),
                kotlinx.serialization.builtins.MapSerializer(
                    String.serializer(),
                    String.serializer(),
                ),
            )
        return file.read() ?: hashPayload(version(id, version)).also { file.write(it) }
    }

    // A takeover snapshot contains player files too. Only a verified registry
    // payload can establish which of those files were shipped by the author.
    internal fun shippedHashes(id: String, version: String): Map<String, String> {
        if (provenance(id, version).read()?.origin != PayloadOrigin.TAKEOVER)
            return hashes(id, version)
        val verified = registryPayload(id, version).read() ?: return emptyMap()
        return if (verified.artifactHash != null)
            verified.payloadHashes + hashes(id, version).filterKeys { it == "meta.json" }
        else emptyMap()
    }

    /** One operation-local index; each candidate is hashed at most once, after size filtering. */
    internal fun versionMatcher(
        preferredVersions: Map<String, String> = emptyMap(),
        onCandidateHash: (Path) -> Unit = {},
    ): (Path, Boolean, Pair<String, String>?) -> Pair<String, String>? {
        val candidates = mutableListOf<Pair<Pair<String, String>, Path>>()
        if (storeRoot.isDirectory())
            Files.list(storeRoot).use { ids ->
                ids.filter { it.isDirectory() }
                    .forEach { id ->
                        Files.list(id).use { versions ->
                            versions
                                .filter { it.isDirectory() }
                                .forEach { v -> candidates += (id.name to v.name) to v }
                        }
                    }
            }
        val sizes = mutableMapOf<Path, Long>()
        val hashes = mutableMapOf<Path, String>()
        fun size(p: Path): Long =
            sizes.getOrPut(p) {
                Files.walk(p).use { files ->
                    files.filter { it.isRegularFile() }.mapToLong { it.fileSize() }.sum()
                }
            }
        return { path, loose, preferred ->
            val bytes = size(path)
            val actual by lazy { treeHash(path) }
            val matches =
                candidates
                    .filter { (_, v) ->
                        val candidate = if (loose) v.resolve(path.name) else v
                        candidate.exists() &&
                            size(candidate) == bytes &&
                            hashes.getOrPut(candidate) {
                                onCandidateHash(candidate)
                                treeHash(candidate)
                            } == actual
                    }
                    .map { it.first }
            require(matches.map { it.first }.distinct().size <= 1) {
                "These files match several different mods. The game files and stored files are unchanged."
            }
            if (preferred in matches) preferred
            else
                matches.find { preferredVersions[it.first] == it.second }
                    ?: matches.maxWithOrNull { x, y -> compareVersions(x.second, y.second) }
        }
    }

    internal fun matchingVersion(
        path: Path,
        loose: Boolean,
        preferred: Pair<String, String>? = null,
    ) = versionMatcher()(path, loose, preferred)

    internal fun unprovenTakeover(id: String, version: String) =
        provenance(id, version).read()?.origin == PayloadOrigin.TAKEOVER &&
            registryPayload(id, version).read()?.artifactHash == null

    /** Learn shipped files without replacing the player's takeover snapshot. */
    internal suspend fun learnShipped(
        mod: CatalogMod,
        artifact: ModVersion,
        downloader: Downloader,
    ) {
        if (!unprovenTakeover(mod.id, artifact.version) || artifact.hash.isNullOrBlank()) return
        downloader
            .download(mod, artifact) {}
            .use { transfer ->
                val source = Path.of(transfer.path)
                require(
                    transfer.origin == PayloadOrigin.REGISTRY_DOWNLOAD && source.isRegularFile()
                )
                val expected = requireNotNull(normalizedHash(artifact.hash))
                require(transfer.verifiedHash == expected && digest(source) == expected)
                val staging = Files.createTempDirectory(home.resolve("staging"), "learn-shipped-")
                try {
                    unpack(source, staging)
                    val record =
                        PayloadProvenance(
                            PayloadOrigin.REGISTRY_DOWNLOAD,
                            artifact.hash,
                            hashPayload(staging),
                        )
                    mutex.withLock { registryPayload(mod.id, artifact.version).write(record) }
                } finally {
                    deleteTree(staging)
                }
            }
    }

    private fun hashPayload(path: Path, scan: Job? = null): Map<String, String> =
        Files.walk(path).use { files ->
            files
                .filter {
                    scan?.ensureActive()
                    it.isRegularFile()
                }
                .toList()
                .associate { path.relativize(it).toString().replace('\\', '/') to digest(it, scan) }
        }

    fun version(id: String, version: String): Path {
        fun noAlias(parent: Path, name: String) {
            if (parent.isDirectory())
                Files.list(parent).use { paths ->
                    require(paths.noneMatch { it.name != name && it.name.equals(name, true) }) {
                        "Name differs only by case: $name"
                    }
                }
        }
        component(id)
        component(version)
        noAlias(storeRoot, id)
        val parent = safe(storeRoot, id)
        noAlias(parent, version)
        return safe(parent, version)
    }

    override suspend fun hasVersion(id: String, version: String): Boolean =
        withContext(Dispatchers.IO) { version(id, version).isDirectory() }

    /** A retry can reuse a previous transfer, but must never replace a shared version. */
    internal fun matchesAgentPayload(id: String, version: String, file: DownloadedFile): Boolean {
        val path = version(id, version)
        val record = provenance(id, version).read() ?: return false
        if (record.origin != file.origin || record.payloadHashes != hashPayload(path)) return false
        return when (file.origin) {
            PayloadOrigin.REGISTRY_DOWNLOAD ->
                record.artifactHash != null && record.artifactHash == file.verifiedHash
            PayloadOrigin.LOCAL_FILE ->
                record.payloadHashes == mapOf(Path.of(file.path).name to file.verifiedHash)
            else -> false
        }
    }

    override suspend fun put(id: String, version: String, file: DownloadedFile) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                undoUntil[id] = undoClock() + 9000
                val source = Path.of(file.path)
                val target = version(id, version)
                // Invalidate replaceability before any payload mutation. An interrupted put
                // must retain bytes, even if its predecessor was a verified download.
                provenance(id, version).write(PayloadProvenance())
                val verifiedHash =
                    file.verifiedHash?.takeIf {
                        file.origin == PayloadOrigin.REGISTRY_DOWNLOAD &&
                            source.isRegularFile() &&
                            it.matches(Regex("[0-9a-f]{64}")) &&
                            digest(source) == it
                    }
                val root = home.resolve("staging")
                Files.createDirectories(root)
                val staging = Files.createTempDirectory(root, "unpack-")
                try {
                    if (source.isDirectory()) copyTreeContents(source, staging)
                    else unpack(source, staging)
                    require(Files.walk(staging).use { it.anyMatch { p -> p.isRegularFile() } }) {
                        "Empty mod payload"
                    }
                    val hashes =
                        JsonFile(
                            home.resolve("hashes/${component(id)}/${component(version)}.json"),
                            kotlinx.serialization.builtins.MapSerializer(
                                String.serializer(),
                                String.serializer(),
                            ),
                        )
                    val payloadHashes = hashPayload(staging)
                    hashes.write(payloadHashes)
                    val stamp = Files.createTempFile(root, "generation-", ".txt")
                    try {
                        stamp.writeText(java.util.UUID.randomUUID().toString())
                        replaceTrees(
                            listOf(
                                target to staging,
                                home.resolve(
                                    "generations/${component(id)}-${component(version)}"
                                ) to stamp,
                            ),
                            home.resolve("transactions"),
                        )
                    } finally {
                        Files.deleteIfExists(stamp)
                    }
                } finally {
                    deleteTree(staging)
                }
                val record = PayloadProvenance(file.origin, verifiedHash, hashPayload(target))
                provenance(id, version).write(record)
                if (verifiedHash != null) registryPayload(id, version).write(record)
                undoUntil[id] = undoClock() + 9000
            }
        }

    override fun protect(ids: Set<String>) {
        synchronized(undoUntil) {
            ids.forEach { undoUntil[it] = undoClock() + 9000 }
        }
    }

    override suspend fun remove(ids: List<String>) =
        withContext(Dispatchers.IO) {
            // Logical removal only. Payloads stay available for Undo and live-game reconciliation.
            ids.forEach {
                component(it)
                undoUntil[it] = undoClock() + 9000
            }
        }

    override suspend fun restore(ids: List<String>) =
        withContext(Dispatchers.IO) {
            ids.forEach { id ->
                component(id)
                require(
                    Files.isDirectory(safe(storeRoot, id)) &&
                        Files.list(safe(storeRoot, id)).use { it.anyMatch { p -> p.isDirectory() } }
                ) {
                    "Stored files are missing for $id."
                }
            }
        }

    override suspend fun addLocal(path: String): Pair<CatalogMod, InstalledMod> =
        withContext(Dispatchers.IO) {
            val input = Path.of(path)
            require(input.isRegularFile()) { "Import file is missing" }
            val hash = digest(input)
            val match =
                catalog().firstNotNullOfOrNull { mod ->
                    mod.versions.firstOrNull { normalizedHash(it.hash) == hash }?.let { mod to it }
                }
            val id = match?.first?.id ?: localModId(input, hash)
            val v = match?.second?.version ?: hash.take(12)
            val mod =
                match?.first
                    ?: CatalogMod(
                        id,
                        input.nameWithoutExtension,
                        versions = listOf(ModVersion(v)),
                        localFile = input.fileName.toString(),
                    )
            put(id, v, DownloadedFile(path, PayloadOrigin.LOCAL_FILE))
            mod to
                InstalledMod(
                    id,
                    if (match == null) ModSource.LOCAL else ModSource.REGISTRY,
                    input.fileName.toString(),
                    setOf(v),
                    v,
                )
        }

    override suspend fun keepInLibrary(id: String, versions: Set<String>): Boolean =
        withContext(Dispatchers.IO) {
            versions.any { provenance(id, it).read()?.origin != PayloadOrigin.REGISTRY_DOWNLOAD }
        }

    private suspend fun treeBytes(root: Path, vararg options: LinkOption): Long {
        val scan = currentCoroutineContext().job
        return Files.walk(root).use { files ->
            files.filter {
                scan.ensureActive()
                it.isRegularFile(*options)
            }.mapToLong { it.fileSize() }.sum()
        }
    }

    override suspend fun installedBytes(state: AppState): Long =
        installedBytesByMod(state).values.sum()

    override suspend fun installedBytesByMod(state: AppState): Map<String, Long> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                // Measure the canonical payloads only. Applied copies in the game folder can
                // contain another mod's add-on directory and would count the same content twice.
                state.installed.values.associate { mod ->
                    ensureActive()
                    mod.id to installedPayloadVersions(mod, state.profiles).sumOf { v ->
                        val root = version(mod.id, v)
                        if (!root.isDirectory()) 0L else treeBytes(root, LinkOption.NOFOLLOW_LINKS)
                    }
                }.filterValues { it > 0L }
            }
        }

    override suspend fun usedBytes(): Long =
        withContext(Dispatchers.IO) {
            (listOf(storeRoot, home.resolve("player-files"), home.resolve("player-edits")) +
                    recoveryCopies(coroutineContext.job))
                .let { outermost(it, coroutineContext.job) }
                .filter { it.exists() }
                .sumOf { root -> treeBytes(root) }
        }

    override suspend fun moveTo(folder: String) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val target = Path.of(folder).toAbsolutePath().normalize()
                val original = storeRoot.toAbsolutePath().normalize()
                if (target == original) return@withLock
                require(!target.startsWith(original) && !original.startsWith(target))
                require(!target.exists() || Files.list(target).use { !it.findAny().isPresent })
                if (original.exists()) copyTree(original, target)
                else Files.createDirectories(target)
                storeRoot = target
                // Keep the original copy recoverable; never delete on a store move.
            }
        }

    /** Apply retention to unreferenced versions; trash is explicit and never automatic. */
    suspend fun unused(state: AppState): List<Path> =
        withContext(Dispatchers.IO) {
            val keepOld =
                when (state.settings.general["keepOld"]?.content) {
                    "None" -> 0
                    "3 versions" -> 3
                    else -> 1
                }
            val root = storeRoot
            if (!root.exists()) return@withContext emptyList()
            Files.list(root).use { ids ->
                ids.toList().flatMap { dir ->
                    ensureActive()
                    if (dir.name.startsWith(".") || !dir.isDirectory()) return@flatMap emptyList()
                    val m = state.installed[dir.name]
                    val referenced =
                        m?.profiles
                            ?.filterKeys { p -> state.profiles.any { it.id == p } }
                            ?.values
                            ?.map { it.version }
                            ?.toSet()
                            .orEmpty() +
                            listOfNotNull(m?.defaultVersion) +
                            state.downloads
                                .filter { it.id == dir.name && it.status == DownloadStatus.ACTIVE }
                                .map { it.version }
                    val versions =
                        Files.list(dir)
                            .use { paths ->
                                paths
                                    .filter { !it.name.startsWith(".") && it.isDirectory() }
                                    .toList()
                            }
                            .sortedWith { a, b -> compareVersions(b.name, a.name) }
                    // Identity alone cannot prove that these are replaceable bytes.
                    val spare =
                        versions.filter {
                            it.name !in referenced &&
                                m?.source != ModSource.LOCAL &&
                                ((undoUntil[dir.name] ?: 0) < undoClock()) &&
                                clearable(dir.name, it.name, coroutineContext.job)
                        }
                    spare.drop(if (m == null) 0 else keepOld)
                }
            }
        }

    override suspend fun unusedBytes(state: AppState): Long =
        withContext(Dispatchers.IO) {
            (unused(state) + clearableRecovery(state)).sumOf { treeBytes(it) }
        }

    private fun recoveryCopies(scan: Job? = null): List<Path> {
        val root = home.resolve("recovery")
        if (!root.isDirectory()) return emptyList()
        val copies =
            Files.list(root).use { files ->
                files
                    .toList()
                    .flatMap { file ->
                        scan?.ensureActive()
                        if (file.isDirectory()) listOf(file)
                        else if (file.name.endsWith(".json"))
                            runCatching {
                                    json
                                        .decodeFromString<Map<String, String>>(file.readText())[
                                            "copies"]
                                        .orEmpty()
                                        .lines()
                                        .filter { it.isNotBlank() }
                                        .map { Path.of(it) }
                                }
                                .getOrDefault(emptyList())
                        else emptyList()
                    }
                    .filter {
                        scan?.ensureActive()
                        it.isDirectory() && !isLink(it)
                    }
            }
        return outermost(copies, scan)
    }

    private fun outermost(paths: List<Path>, scan: Job?): List<Path> {
        val roots = paths.toSet()
        return roots.filter { path ->
            scan?.ensureActive()
            generateSequence(path.parent) { it.parent }.none { it in roots }
        }
    }

    internal fun recoveryOverLimit(): Boolean {
        val copies = recoveryCopies()
        if (copies.size > 100) return true
        return copies.sumOf { root ->
            Files.walk(root).use { files ->
                files.filter { it.isRegularFile() }.mapToLong { it.fileSize() }.sum()
            }
        } > 256L * 1024 * 1024
    }

    /** Only remove old recovery trees whose every byte also exists outside recovery. */
    private suspend fun clearableRecovery(state: AppState): List<Path> {
        val scan = currentCoroutineContext().job
        val copies = recoveryCopies(scan)
        val cutoff = System.currentTimeMillis() - 9000
        val candidates = copies.filter { it.getLastModifiedTime().toMillis() < cutoff }
        if (candidates.isEmpty()) return emptyList()
        val live = mutableSetOf<String>()
        val roots =
            listOfNotNull(
                storeRoot,
                home.resolve("player-files"),
                home.resolve("player-edits"),
                home.resolve("profiles"),
                state.game.folder?.let { Path.of(it).resolve("BepInEx") },
            )
        roots
            .filter { it.exists() }
            .forEach { folder ->
                Files.walk(folder).use { paths ->
                    paths
                        .filter { file ->
                            scan.ensureActive()
                            file.isRegularFile() &&
                                !isLink(file) &&
                                copies.none { file.startsWith(it) }
                        }
                        .forEach { live += digest(it, scan) }
                }
            }
        return candidates.filter { folder ->
            Files.walk(folder).use { files ->
                files.filter { it.isRegularFile() }.allMatch { digest(it, scan) in live }
            }
        }
    }

    override suspend fun clearUnused(state: AppState) = clearUnused { state }

    override suspend fun clearUnused(current: () -> AppState) =
        withContext(Dispatchers.IO) {
            val state = current()
            require(!state.gameRunning && !gameProcessRunning()) {
                "Close the game before clearing downloaded files."
            }
            mutex.withLock {
                val state = current()
                unused(state).forEach { path ->
                    synchronized(undoUntil) {
                        if ((undoUntil[path.parent.name] ?: 0) < undoClock())
                            deleteTree(path)
                    }
                }
                // Recompute after retention: a payload just deleted cannot protect recovery.
                clearableRecovery(state).forEach(::deleteTree)
            }
        }
}

internal fun copyTreeContents(from: Path, to: Path, link: Boolean = false) {
    Files.list(from).use { it.forEach { p -> copyTree(p, safe(to, p.name), link) } }
}
