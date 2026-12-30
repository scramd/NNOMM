package nnomm.core.store

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonPrimitive
import nnomm.core.io.*
import nnomm.core.model.*
import nnomm.core.rules.*
import nnomm.core.settings.*

/**
 * UI collects [state]. Actions return immediately; all IO uses the supplied worker scope. Call
 * [close] when the application closes. Inject a scope to control scheduling in tests.
 */
class AppStore(initial: AppState, val io: AppIo, scope: CoroutineScope? = null) : AutoCloseable {
    private val worker =
        CoroutineScope(
            (scope?.coroutineContext ?: Dispatchers.IO) +
                SupervisorJob(scope?.coroutineContext?.get(Job))
        )
    private val closing = java.util.concurrent.atomic.AtomicBoolean()
    private val closed = CompletableDeferred<Unit>()
    private val mutable = MutableStateFlow(initial.copy(packSource = io.packSource))
    val state: StateFlow<AppState> = mutable.asStateFlow()
    private val listInputs =
        state
            .map {
                it.copy(
                    downloads = emptyList(),
                    toasts = emptyList(),
                    releaseNotes = emptyMap(),
                    notesStatus = emptyMap(),
                    metadataStatus = emptyMap(),
                    storeUnusedMb = null,
                    storeUnusedKb = null,
                    storeScanStatus = LoadStatus.IDLE,
                    storeUsedBytes = 0,
                    installedBytesByMod = null,
                    gameStarting = false,
                    localChanges = emptyList(),
                    updatingGameFolder = false,
                )
            }
            .distinctUntilChanged()
    val libraryRows: StateFlow<List<LibraryRow>> =
        listInputs.map(::libraryView).stateIn(worker, SharingStarted.Eagerly, libraryView(initial))
    val libraryCounts: StateFlow<Map<String, Int>> =
        listInputs.map(::libCounts).stateIn(worker, SharingStarted.Eagerly, libCounts(initial))
    val browseRows: StateFlow<List<BrowseRow>> =
        listInputs.map(::browseList).stateIn(worker, SharingStarted.Eagerly, browseList(initial))
    val browseTagCounts: StateFlow<Map<String, Int>> =
        listInputs.map(::tagCounts).stateIn(worker, SharingStarted.Eagerly, tagCounts(initial))
    val sidebarNumbers: StateFlow<Pair<Int, Int>> =
        listInputs
            .map { onCount(it) to updates(it).size }
            .stateIn(worker, SharingStarted.Eagerly, onCount(initial) to updates(initial).size)
    private val lock = Any()
    private var sequence = 0L
    private val slots = Semaphore(3)
    private val metadataSlots = Semaphore(1)
    private val backgroundMetadataSlots = Semaphore(1)
    private val jobs = mutableMapOf<String, Job>()
    private val transfers = mutableMapOf<String, Deferred<Unit>>()
    private var appliedPlan: GamePlan? = null
    private var applyPending = false
    private var queuedLoaderRequest = false

    // Preserve disk mutation order, including an Undo issued before remove finishes.
    private val diskQueue = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val diskWorker =
        worker.launch {
            // A scan is read-only. Close its file handles before mutating the store (especially
            // on Windows), and restart it from the latest state once the queue is quiet.
            var scan: Job? = null
            for (operation in diskQueue) {
                scan?.cancelAndJoin()
                try {
                    try {
                        operation()
                    } finally {
                        change {
                            it.copy(
                                gameIoPending =
                                    io.gameFolder.recoveryPending ||
                                        (it.gameIoPending && it.gameRunning)
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    io.logger.error("action", e)
                    toast("The action could not be completed. Your files have been kept.")
                }
                scan = launch {
                    val estimate = state.value.storeScanStatus == LoadStatus.LOADING
                    try {
                        updateStoreUsage(estimate)
                        if (estimate) change { it.copy(storeScanStatus = LoadStatus.READY) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ensureActive()
                        io.logger.error("store usage", e)
                        if (estimate) change { it.copy(storeScanStatus = LoadStatus.FAILED) }
                    }
                }
            }
            scan?.cancelAndJoin()
        }

    private fun disk(block: suspend () -> Unit) {
        if (!diskQueue.trySend(block).isSuccess) return
    }

    // Measure the Library at startup and after disk changes.
    // Only the real app has persistence and a mod store on disk; demo and test stores skip this.
    init {
        if (io.persistence != null) disk {}
    }

    private suspend fun <T> diskAwait(block: suspend () -> T): T {
        if (closing.get()) throw CancellationException("Store is closing")
        val caller = currentCoroutineContext()
        val result = CompletableDeferred<T>()
        val sent =
            diskQueue.trySend {
                try {
                    caller.ensureActive()
                    result.complete(block())
                } catch (e: Exception) {
                    result.completeExceptionally(e)
                }
            }
        if (!sent.isSuccess) throw CancellationException("Store is closed")
        return result.await()
    }

    private val conflictObserver =
        io.gameFolder.placementConflicts?.let { flow ->
            worker.launch {
                flow.collect { value -> change { it.copy(placementConflicts = value) } }
            }
        }
    private val placementObserver =
        io.gameFolder.applyProblems?.let { flow ->
            worker.launch { flow.collect { value -> change { it.copy(applyProblems = value) } } }
        }
    private val launcherObserver =
        worker.launch {
            io.launcher.running.collect { running ->
                val wasRunning = state.value.gameRunning
                change {
                    it.copy(
                        gameRunning = running,
                        gameStarting = if (running) false else it.gameStarting,
                    )
                }
                if (wasRunning && !running) {
                    disk {
                        io.gameFolder.recoverPending()
                        change { it.copy(gameIoPending = io.gameFolder.recoveryPending) }
                        if (state.value.deferredModChange) {
                            try {
                                prepareGameFolder(state.value, modAction = false)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                io.logger.error("deferred apply", e)
                                toast(
                                    if (e is LoaderInstallFailure)
                                        "Could not install the mod loader. ${loaderFailureHelp(e)}"
                                    else "Could not apply mod changes. Your files have been kept.",
                                    "Retry",
                                    undo = { retryApply() },
                                )
                            }
                        }
                    }
                }
            }
        }
    private val metadataRequested = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val catalogMetadata =
        worker.launch {
            state
                .map { s -> s.catalog.map { it.id to it.versions.map { v -> v.version } } }
                .distinctUntilChanged()
                .collect {
                    yield()
                    loadMetadata(backgroundLoad = true)
                }
        }

    private var saveFailed = false
    @OptIn(FlowPreview::class)
    private val persistenceJob =
        io.persistence?.let { persistence ->
            worker.launch {
                state.debounce(350).collect { snapshot ->
                    try {
                        persistence.save(snapshot)
                        saveFailed = false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        /* Report once; avoid a toast/save failure loop. */
                        if (!saveFailed) {
                            saveFailed = true
                            io.logger.error("save", e)
                            toast("Could not save your changes.", ms = 30000)
                        }
                    }
                }
            }
        }

    internal suspend fun awaitDiskIdle() {
        diskAwait {}
        state.first { it.storeScanStatus != LoadStatus.LOADING }
    }

    internal fun <T> agentAction(checkAccess: () -> Unit, action: () -> T): T =
        synchronized(lock) {
            check(!closing.get()) { "NNOMM is closing." }
            checkAccess()
            action()
        }

    internal suspend fun commitAgentBatch(
        before: AppState,
        next: AppState,
        requested: Set<String>,
        checkAccess: () -> Unit,
        prepare: suspend () -> Unit,
    ) = diskAwait {
        fun validate() {
            val current = state.value
            checkAgentReady(current, before.profileId)
            batchCheck(!applyPending && current.sameAgentInputs(before)) {
                "The profile or Library changed. Read it again before retrying."
            }
            checkAccess()
        }
        agentAction(::validate) {}
        prepare()
        val plan = gamePlan(next)
        val previous = gamePlan(before).versions
        val deploy = plan.versions != previous || before.profileId != next.profileId
        val folder = io.gameFolder as? nnomm.core.io.real.RealGameFolder
        if (deploy) {
            batchCheck(!io.gameFolder.recoveryPending) { "Finish recovery first." }
            if (plan.versions.isNotEmpty()) {
                val info = io.gameFolder.inspect(requireNotNull(plan.folder))
                batchCheck(info.loaderPresent && info.loaderComplete && !info.loaderRecoveryPending) {
                    "The mod loader needs attention in NNOMM."
                }
            }
        }
        batchCheck(folder?.gameRunningNow() != true) { "The game started during preparation." }
        agentAction(::validate) {}
        // Starting deployment commits the operation. Finish even if access ends during I/O.
        // Do not publish profile edits before successful placement, or defer a failed apply.
        try {
            if (deploy) {
                synchronized(lock) { appliedPlan = null }
                io.gameFolder.apply(plan)
                check(io.gameFolder.applySucceeded)
            }
            if (deploy || requested.any { it in plan.versions })
                folder?.verifyAgentDeployment(plan, requested)
            synchronized(lock) {
                val current = state.value
                check(current.profileId == before.profileId && current.sameAgentInputs(before))
                change {
                    it.copy(
                        profileId = next.profileId,
                        catalog = it.catalog + next.catalog.drop(before.catalog.size),
                        installed = next.installed,
                    )
                }
                if (deploy) appliedPlan = plan
            }
            io.persistence?.save(state.value)
        } catch (e: Exception) {
            throw AgentBatchError(
                "Could not verify or save the change. Inspect NNOMM and deployed files before retrying.",
                e,
            )
        }
    }

    internal suspend fun agentUninstall(before: AppState, id: String, checkAccess: () -> Unit) {
        val keep = before.installed.filterKeys { it == id }
        commitAgentBatch(before, before.copy(installed = before.installed - id), emptySet(), checkAccess) {
            io.modStore.protect(setOf(id))
            io.modStore.remove(listOf(id))
        }
        toast("Uninstalled ${before.mod(id).name} from all profiles", "Undo", ms = 8000,
            undo = { restoreRemoved(listOf(id), keep) })
    }

    internal suspend fun agentLaunch(before: AppState, checkAccess: () -> Unit) {
        fun validate() {
            val s = state.value
            batchCheck(s.profileId == before.profileId && s.sameAgentInputs(before) &&
                !s.gameRunning && !s.deferredModChange && s.trouble == null &&
                !s.gameIoPending && !io.launcher.running.value && !applyPending) {
                "The game or profile changed before launch."
            }
            checkAccess()
        }
        agentAction(::validate) {
            batchCheck(!state.value.gameStarting) { "Already starting." }
            change { it.copy(gameStarting = true) }
        }
        try {
            diskAwait {
                agentAction(::validate) {}
                val plan = gamePlan(before)
                val folder = requireNotNull(plan.folder)
                if (plan.versions.isNotEmpty()) {
                    val game = io.gameFolder.inspect(folder)
                    batchCheck(game.loaderPresent && game.loaderComplete && !game.loaderRecoveryPending) {
                        "Check the mod loader before launching."
                    }
                }
                agentAction(::validate) {}
                if (plan != synchronized(lock) { appliedPlan }) {
                    synchronized(lock) { appliedPlan = null }
                    io.gameFolder.apply(plan)
                    check(io.gameFolder.applySucceeded)
                    synchronized(lock) { appliedPlan = plan }
                }
                agentAction(::validate) {}
                io.gameFolder.setConsole(folder, before.settings.bool("console", before.profileId))
                agentAction(::validate) {}
                io.launcher.start(before, false)
            }
        } catch (e: Exception) {
            change { it.copy(gameStarting = false) }
            throw e
        }
        background {
            delay(60000)
            if (state.value.gameStarting && !state.value.gameRunning) {
                change { it.copy(gameStarting = false) }
                toast("Nuclear Option did not start. Try Play again.")
            }
        }
    }

    suspend fun flush() {
        io.persistence?.save(state.value)
        io.settingsFile.write(state.value.settings)
    }

    private fun change(f: (AppState) -> AppState) {
        synchronized(lock) { mutable.value = f(mutable.value) }
    }

    private fun background(block: suspend () -> Unit) =
        worker.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                io.logger.error("action", e)
                toast("The action could not be completed. Your files have been kept.")
            }
        }

    fun toast(
        text: String,
        action: String? = null,
        target: UiAction? = null,
        ms: Long = 7000,
        undo: (() -> Unit)? = null,
    ): Long {
        val id = synchronized(lock) { ++sequence }
        change {
            it.copy(toasts = (it.toasts + Toast(id, text, action, target, ms, undo)).takeLast(3))
        }
        worker.launch {
            delay(ms)
            change { it.copy(toasts = it.toasts.filterNot { t -> t.id == id }) }
        }
        return id
    }

    fun dismissToast(id: Long) {
        change { it.copy(toasts = it.toasts.filterNot { t -> t.id == id }) }
    }

    fun runToast(id: Long): UiAction? {
        val t =
            synchronized(lock) {
                val found = state.value.toasts.find { it.id == id } ?: return null
                dismissToast(id)
                found
            }
        t.callback?.invoke()
        return t.target
    }

    fun undo() {
        state.value.toasts.lastOrNull { it.action == "Undo" }?.let { runToast(it.id) }
    }

    private fun setProfileMod(
        s: AppState,
        id: String,
        p: String,
        on: Boolean? = null,
        version: String? = null,
        pinned: Boolean? = null,
    ): AppState {
        val m = s.installed[id] ?: return s
        val old = m.profiles[p] ?: ProfileMod(false, m.defaultVersion)
        val v = version ?: old.version
        return s.copy(
            installed =
                s.installed +
                    (id to
                        m.copy(
                            versions = m.versions + v,
                            profiles =
                                m.profiles +
                                    (p to
                                        old.copy(
                                            on = on ?: old.on,
                                            version = v,
                                            pinned = pinned ?: old.pinned,
                                        )),
                        ))
        )
    }

    private fun resolvedPlan(s: AppState) = gamePlan(s)

    private class LoaderInstallFailure(cause: Exception) : Exception(cause)

    private val incompleteLoaderNotices = mutableSetOf<String>()

    private fun installBlock(game: GameInfo): LoaderInstallBlocked? =
        if (game.loaderPresent || game.loaderRecoveryPending) null
        else if (game.changedLoaderBinaries.isNotEmpty())
            LoaderInstallBlocked(game.changedLoaderBinaries)
        else if (game.foreignLoaderBinaries.isNotEmpty())
            LoaderInstallBlocked(game.foreignLoaderBinaries, foreign = true)
        else null

    private suspend fun prepareGameFolder(snapshot: AppState, modAction: Boolean = true) {
        val folder = snapshot.game.folder ?: return
        if (snapshot.game.folderMissing) return
        if (io.launcher.running.value || state.value.gameRunning) {
            change { it.copy(deferredModChange = true) }
            io.persistence?.save(state.value)
            return
        }
        synchronized(lock) { appliedPlan = null }
        val beforeInstall =
            if (
                modAction &&
                    onCount(snapshot) > 0 &&
                    (snapshot.game.loaderRecoveryPending ||
                        snapshot.game.changedLoaderBinaries.isNotEmpty() ||
                        snapshot.game.foreignLoaderBinaries.isNotEmpty())
            )
                io.gameFolder.inspect(folder).also { game -> change { it.copy(game = game) } }
            else snapshot.game
        if (modAction && onCount(snapshot) > 0)
            installBlock(beforeInstall)?.let { throw LoaderInstallFailure(it) }
        if (onCount(snapshot) > 0) {
            if (
                beforeInstall.loaderPresent &&
                    !beforeInstall.loaderComplete &&
                    !beforeInstall.loaderResumeAllowed &&
                    beforeInstall.changedLoaderBinaries.isNotEmpty() &&
                    incompleteLoaderNotices.add(beforeInstall.folder ?: folder)
            )
                toast(
                    "The mod loader is missing some files, and you changed ${beforeInstall.changedLoaderBinaries.joinToString(", ")}, so NNOMM did not add them. If mods do not load, restore BepInEx 5.4.23.4.",
                    ms = 30000,
                )
        }
        if (
            modAction &&
                onCount(snapshot) > 0 &&
                (beforeInstall.loaderRecoveryPending ||
                    !beforeInstall.loaderPresent ||
                    (!beforeInstall.loaderComplete && beforeInstall.loaderResumeAllowed))
        ) {
            try {
                io.gameFolder.installLoader(folder)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw LoaderInstallFailure(e)
            }
            val game = io.gameFolder.inspect(folder)
            change { it.copy(game = game) }
            installBlock(game)?.let { throw LoaderInstallFailure(it) }
            // A pending recovery of a complete loader is not a new installation.
            if (
                !(beforeInstall.loaderPresent && beforeInstall.loaderComplete) &&
                    game.loaderPresent &&
                    game.loaderVersion == "5.4.23.4" &&
                    game.loaderComplete
            )
                announceLoaderInstalled(game)
        }
        val plan = gamePlan(snapshot)
        io.gameFolder.apply(plan)
        if (io.gameFolder.applySucceeded) {
            synchronized(lock) { appliedPlan = plan }
            change { it.copy(deferredModChange = false) }
        } else {
            error("Some changes are pending. Retry or take over existing mods before Play.")
        }
    }

    private fun applyAndSave(force: Boolean = false, allowLoader: Boolean = false) {
        if (io.persistence == null) background { io.settingsFile.write(state.value.settings) }
        synchronized(lock) {
            queuedLoaderRequest = queuedLoaderRequest || allowLoader
            if (applyPending) return
            if (
                !force &&
                    resolvedPlan(state.value) == appliedPlan &&
                    (!queuedLoaderRequest ||
                        (state.value.game.loaderPresent &&
                            !state.value.game.loaderRecoveryPending &&
                            (state.value.game.loaderComplete ||
                                !state.value.game.loaderResumeAllowed)) ||
                        onCount(state.value) == 0)
            ) {
                queuedLoaderRequest = false
                return
            }
            applyPending = true
            disk {
                val (installLoader, snapshot) =
                    synchronized(lock) {
                        applyPending = false
                        // Folder contents are unknown until this apply ends; an Undo to the previous plan must queue again.
                        appliedPlan = null
                        val loader = queuedLoaderRequest.also { queuedLoaderRequest = false }
                        loader to state.value
                    }
                val updating = snapshot.game.folder != null && !snapshot.game.folderMissing &&
                    !snapshot.gameRunning && !io.launcher.running.value
                val started = System.nanoTime()
                if (updating) change { it.copy(updatingGameFolder = true) }
                try {
                    prepareGameFolder(snapshot, modAction = installLoader)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    change { it.copy(deferredModChange = true) }
                    io.persistence?.save(state.value)
                    io.logger.error("apply", e)
                    toast(
                        if (e is LoaderInstallFailure)
                            "Could not install the mod loader. ${loaderFailureHelp(e)}"
                        else "Could not apply mod changes. Your files have been kept.",
                        "Retry",
                        undo = { applyAndSave(force = true, allowLoader = installLoader) },
                    )
                } finally {
                    if (updating) change { it.copy(updatingGameFolder = false) }
                    val elapsed = (System.nanoTime() - started) / 1_000_000
                    if (elapsed >= 2000) io.logger.slow("Applying mod changes took $elapsed ms")
                }
            }
        }
    }

    private fun queue(
        id: String,
        kind: DownloadKind,
        p: String = state.value.profileId,
        version: String? = null,
        quiet: Boolean = false,
        with: List<String> = emptyList(),
    ) {
        synchronized(lock) {
            val s = state.value
            val requested = version ?: availableVersion(s, id)?.version
            if (requested == null) {
                toast("No version of ${s.mod(id).name} is available")
                return
            }
            if (
                requested in s.installed[id]?.versions.orEmpty() &&
                    s.installed[id]?.fileMissing == false &&
                    kind !in setOf(DownloadKind.REPAIR, DownloadKind.REPAIRPROBLEM)
            ) {
                background {
                    if (!diskAwait { io.modStore.hasVersion(id, requested) }) {
                        toast("Version $requested is not available")
                        return@background
                    }
                    change {
                        setProfileMod(
                            it,
                            id,
                            p,
                            on = if (kind == DownloadKind.INSTALL) true else null,
                            version = requested,
                        )
                    }
                    applyAndSave(
                        allowLoader = kind == DownloadKind.INSTALL && p == state.value.profileId
                    )
                }
                return
            }
            if (s.mod(id).versions.none { it.version == requested }) {
                toast("Version $requested is not available")
                return
            }
            val key = "$id/$requested/$p"
            if (jobs[key]?.isActive == true) return
            val x = s.mod(id)
            val requestedFile =
                x.versions
                    .find { it.version == requested }
                    ?.let { it.fileName ?: it.downloadUrl?.substringBefore('?') }
                    .orEmpty()
                    .lowercase()
            if (requestedFile.endsWith(".rar")) {
                toast("This version uses an archive format NNOMM cannot install yet.")
                return
            }
            val v = requested
            val d = Download(id, kind, p, v, quiet = quiet, withDependencies = with)
            change {
                it.copy(
                    downloads =
                        it.downloads.filterNot {
                            it.id == id && it.profile == p && it.version == v
                        } + d
                )
            }
            val job =
                worker.launch(start = CoroutineStart.LAZY) {
                    try {
                        val transferKey = "$id/$v"
                        val transfer =
                            synchronized(lock) {
                                if (transfers[transferKey]?.isCancelled == true)
                                    transfers.remove(transferKey)
                                transfers.getOrPut(transferKey) {
                                    worker
                                        .async(start = CoroutineStart.LAZY) {
                                            // Only the network transfer takes a download slot. Storing waits for the
                                            // disk queue (shared with game-folder changes); holding a slot there made
                                            // a pack's downloads wait for each other.
                                            val file = slots.withPermit {
                                                val artifact = x.versions.first { it.version == v }
                                                var lastProgress = Long.MIN_VALUE
                                                var lastPercent = -2
                                                val file =
                                                    io.downloader.download(x, artifact) { pct ->
                                                        val now = System.nanoTime()
                                                        val percent = pct.coerceIn(-1, 99)
                                                        if (
                                                            percent != lastPercent &&
                                                                (lastProgress == Long.MIN_VALUE ||
                                                                    now - lastProgress >=
                                                                        100_000_000L)
                                                        ) {
                                                            lastProgress = now
                                                            lastPercent = percent
                                                            change { st ->
                                                                st.copy(
                                                                    downloads =
                                                                        st.downloads.map {
                                                                            if (
                                                                                it.id == id &&
                                                                                    it.version == v
                                                                            )
                                                                                it.copy(
                                                                                    percent =
                                                                                        percent
                                                                                )
                                                                            else it
                                                                        }
                                                                )
                                                            }
                                                        }
                                                    }
                                                file
                                            }
                                            try {
                                                diskAwait {
                                                    ensureActive()
                                                    io.modStore.put(id, v, file)
                                                }
                                            } finally {
                                                file.close()
                                            }
                                        }
                                        .also { transfer ->
                                            transfer.invokeOnCompletion {
                                                synchronized(lock) {
                                                    if (transfers[transferKey] === transfer)
                                                        transfers.remove(transferKey)
                                                }
                                            }
                                        }
                                }
                            }
                        transfer.await()
                        ensureActive()
                        run {
                            var finished = false
                            change { st ->
                                if (
                                    st.profiles.none { it.id == p } ||
                                        ((kind == DownloadKind.UPDATE ||
                                            kind in
                                                setOf(
                                                    DownloadKind.REPAIR,
                                                    DownloadKind.REPAIRPROBLEM,
                                                )) && id !in st.installed)
                                )
                                    return@change st.copy(
                                        downloads =
                                            st.downloads.map {
                                                if (
                                                    it.id == id &&
                                                        it.profile == p &&
                                                        it.version == v
                                                )
                                                    it.copy(percent = 100)
                                                else it
                                            }
                                    )
                                finished = true
                                val next =
                                    if (kind == DownloadKind.UPDATE)
                                        setProfileMod(st, id, p, version = v)
                                    else if (
                                        kind in
                                            setOf(DownloadKind.REPAIR, DownloadKind.REPAIRPROBLEM)
                                    ) {
                                        val m = st.installed[id]
                                        if (m == null) st
                                        else
                                            st.copy(
                                                installed =
                                                    st.installed +
                                                        (id to m.copy(fileMissing = false))
                                            )
                                    } else {
                                        val old = st.installed[id]
                                        val m =
                                            old
                                                ?: InstalledMod(
                                                    id,
                                                    versions = setOf(v),
                                                    defaultVersion = v,
                                                    profiles =
                                                        st.profiles.associate {
                                                            it.id to ProfileMod(false, v)
                                                        },
                                                )
                                        setProfileMod(
                                            st.copy(
                                                installed =
                                                    st.installed +
                                                        (id to m.copy(fileMissing = false))
                                            ),
                                            id,
                                            p,
                                            true,
                                            v,
                                        )
                                    }
                                next.copy(
                                    downloads =
                                        next.downloads.map {
                                            if (it.id == id && it.profile == p && it.version == v)
                                                it.copy(percent = 100)
                                            else it
                                        }
                                )
                            }
                            if (finished && !quiet) {
                                if (kind in setOf(DownloadKind.REPAIR, DownloadKind.REPAIRPROBLEM))
                                    toast(
                                        if (kind == DownloadKind.REPAIRPROBLEM) "Repaired ${x.name}"
                                        else "Downloaded ${x.name} again"
                                    )
                                else if (kind == DownloadKind.UPDATE)
                                    toast(
                                        "Updated ${x.name} to ${v}",
                                        "What's new",
                                        UiAction("openMod", id, "new"),
                                    )
                                else
                                    toast(
                                        "Installed ${x.name} and turned it on in ${state.value.profile(p).name}",
                                        "Undo",
                                        undo = { uninstallSilently(listOf(id) + with) },
                                    )
                            }
                            applyAndSave(
                                allowLoader =
                                    kind == DownloadKind.INSTALL && p == state.value.profileId,
                                force =
                                    kind in setOf(DownloadKind.REPAIR, DownloadKind.REPAIRPROBLEM),
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        change {
                            it.copy(
                                downloads =
                                    it.downloads.map { d ->
                                        if (d.id == id && d.profile == p && d.version == v)
                                            d.copy(
                                                error =
                                                    "Download failed. Retry when you have a connection."
                                            )
                                        else d
                                    }
                            )
                        }
                        io.logger.error("download", e)
                        toast("Could not download ${x.name}.")
                    }
                }
            jobs[key] = job
            job.invokeOnCompletion { cause ->
                synchronized(lock) {
                    if (jobs[key] === job) {
                        jobs.remove(key)
                        if (cause is CancellationException)
                            change { st ->
                                st.copy(
                                    downloads =
                                        st.downloads.filterNot {
                                            it.id == id && it.profile == p && it.version == v
                                        }
                                )
                            }
                    }
                }
            }
            job.start()
        }
    }

    private data class DepPlan(val id: String, val version: String, val kind: DownloadKind)

    /** Active atomic batches: targetKey -> download triples (id, profile, version). */
    private val batchItems = mutableMapOf<String, Set<Triple<String, String, String>>>()

    /** Active atomic batches: targetKey -> (profileId, full dependency id closure). */
    private val batchAllDeps = mutableMapOf<String, Pair<String, Set<String>>>()

    private fun isRowUsedByOtherBatch(
        triple: Triple<String, String, String>,
        exceptTargetKey: String,
    ): Boolean =
        synchronized(lock) {
            val rowKey = "${triple.first}/${triple.third}/${triple.second}"
            batchItems.any { (k, items) -> k != exceptTargetKey && triple in items } ||
                jobs.any { (k, job) -> k != exceptTargetKey && job.isActive && k == rowKey }
        }

    private fun isTransferUsedByOtherBatch(
        transferKey: String,
        exceptTargetKey: String,
    ): Boolean =
        synchronized(lock) {
            batchItems.any { (k, items) ->
                k != exceptTargetKey && items.any { "${it.first}/${it.third}" == transferKey }
            } ||
                jobs.any { (k, job) ->
                    k != exceptTargetKey && job.isActive && k.startsWith("$transferKey/")
                }
        }

    private fun isVersionStoredLocally(s: AppState, id: String, v: String): Boolean =
        v in s.installed[id]?.versions.orEmpty() && s.installed[id]?.fileMissing == false

    private fun unavailableReasonFor(
        s: AppState,
        id: String,
        v: String,
        forceDownload: Boolean = false,
    ): String? {
        if (!forceDownload && isVersionStoredLocally(s, id, v)) return null
        val artifact =
            s.mod(id).versions.find { it.version == v }
                ?: return "Version $v of ${s.mod(id).name} is not available"
        val file =
            (artifact.fileName ?: artifact.downloadUrl?.substringBefore('?')).orEmpty().lowercase()
        if (file.endsWith(".rar"))
            return "This version uses an archive format NNOMM cannot install yet."
        return null
    }

    private suspend fun ensureStored(
        id: String,
        v: String,
        x: CatalogMod,
        forceDownload: Boolean = false,
    ) {
        if (
            !forceDownload &&
                isVersionStoredLocally(state.value, id, v) &&
                diskAwait { io.modStore.hasVersion(id, v) }
        ) {
            return
        }
        val transferKey = "$id/$v"
        val transfer =
            synchronized(lock) {
                if (transfers[transferKey]?.isCancelled == true) transfers.remove(transferKey)
                transfers.getOrPut(transferKey) {
                    worker
                        .async(start = CoroutineStart.LAZY) {
                            // Only the network transfer takes a download slot. Storing waits for
                            // the disk queue (shared with game-folder changes); holding a slot
                            // there made a pack's downloads wait for each other.
                            val file = slots.withPermit {
                                val artifact = x.versions.first { it.version == v }
                                var lastProgress = Long.MIN_VALUE
                                var lastPercent = -2
                                val file =
                                    io.downloader.download(x, artifact) { pct ->
                                        val now = System.nanoTime()
                                        val percent = pct.coerceIn(-1, 99)
                                        if (
                                            percent != lastPercent &&
                                                (lastProgress == Long.MIN_VALUE ||
                                                    now - lastProgress >= 100_000_000L)
                                        ) {
                                            lastProgress = now
                                            lastPercent = percent
                                            change { st ->
                                                st.copy(
                                                    downloads =
                                                        st.downloads.map {
                                                            if (it.id == id && it.version == v)
                                                                it.copy(percent = percent)
                                                            else it
                                                        }
                                                )
                                            }
                                        }
                                    }
                                file
                            }
                            try {
                                diskAwait {
                                    ensureActive()
                                    io.modStore.put(id, v, file)
                                }
                            } finally {
                                file.close()
                            }
                        }
                        .also { transfer ->
                            transfer.invokeOnCompletion {
                                synchronized(lock) {
                                    if (transfers[transferKey] === transfer)
                                        transfers.remove(transferKey)
                                }
                            }
                        }
                }
            }
        transfer.await()
        currentCoroutineContext().ensureActive()
    }

    private fun announceLoaderInstalled(game: GameInfo) {
        toast("Installed the mod loader BepInEx 5.4.23.4. Mods need it to run.")
        if (System.getProperty("os.name").startsWith("Linux", true)) {
            toast(
                if (game.platform == GamePlatform.LINUX_NATIVE)
                    "For mods on native Linux, set ./run_bepinex.sh %command% in this game's Steam launch options."
                else
                    "For mods under Proton, set WINEDLLOVERRIDES=\"winhttp.dll=n,b\" %command% in this game's Steam launch options.",
                ms = 30000,
            )
        }
    }

    private fun resolveDependencyPlan(
        s: AppState,
        id: String,
        targetVersion: String,
        p: String,
    ): Triple<List<DepPlan>, List<PackageReference>, String?> {
        if (!s.settings.bool("autoDeps", p)) return Triple(emptyList(), emptyList(), null)
        val deps = dependencyClosure(s, id, targetVersion)
        val plans = mutableListOf<DepPlan>()
        for (dep in deps) {
            val installedDep = s.installed[dep.id]
            if (installedDep == null) {
                val depVer = dep.version ?: availableVersion(s, dep.id)?.version
                if (depVer == null) {
                    return Triple(
                        emptyList(),
                        emptyList(),
                        "Required mod ${s.mod(dep.id).name} has no version available.",
                    )
                }
                plans += DepPlan(dep.id, depVer, DownloadKind.INSTALL)
            } else {
                val currentVer = verOf(s, dep.id, p).orEmpty()
                val needsUpgrade =
                    dep.version != null && compareVersions(dep.version, currentVer) > 0
                if (needsUpgrade) {
                    if (packManaged(s, dep.id, p)) {
                        return Triple(
                            emptyList(),
                            emptyList(),
                            "${s.mod(id).name} needs ${s.mod(dep.id).name} ${dep.version}, which is set by the modpack.",
                        )
                    }
                    if (isPinned(s, dep.id, p)) {
                        return Triple(
                            emptyList(),
                            emptyList(),
                            "${s.mod(id).name} needs ${s.mod(dep.id).name} ${dep.version}, but you keep $currentVer.",
                        )
                    }
                    plans += DepPlan(dep.id, dep.version, DownloadKind.UPDATE)
                } else if (installedDep.fileMissing) {
                    if (installedDep.source == ModSource.LOCAL) {
                        return Triple(
                            emptyList(),
                            emptyList(),
                            "${s.mod(id).name} needs local mod ${s.mod(dep.id).name}, whose file is missing.",
                        )
                    }
                    val repairVer =
                        currentVer.ifEmpty {
                            dep.version ?: availableVersion(s, dep.id)?.version.orEmpty()
                        }
                    if (repairVer.isEmpty()) {
                        return Triple(
                            emptyList(),
                            emptyList(),
                            "${s.mod(id).name} needs ${s.mod(dep.id).name}, whose file is missing.",
                        )
                    }
                    plans += DepPlan(dep.id, repairVer, DownloadKind.REPAIR)
                }
            }
        }
        return Triple(plans, deps, null)
    }

    private fun unplannedDependencyError(
        st: AppState,
        parentId: String,
        p: String,
        allDeps: List<PackageReference>,
        plannedDepIds: Set<String>,
    ): String? {
        for (dep in allDeps) {
            if (dep.id in plannedDepIds) continue
            val existing = st.installed[dep.id]
            if (existing == null || existing.fileMissing) {
                return "Could not finish ${st.mod(parentId).name}: required mod ${st.mod(dep.id).name} is missing."
            }
            if (dep.version != null) {
                val currentVer = verOf(st, dep.id, p).orEmpty()
                if (compareVersions(currentVer, dep.version) < 0) {
                    return "Could not finish ${st.mod(parentId).name}: required mod ${st.mod(dep.id).name} is now on $currentVer instead of ${dep.version}."
                }
            }
        }
        return null
    }

    private fun undoAtomicInstall(
        targetId: String,
        profileId: String,
        newlyInstalledDeps: List<String>,
        previousDepStates: Map<String, ProfileMod>,
        committedDepStates: Map<String, ProfileMod>,
        preExistingDependentsByDep: Map<String, Set<String>>,
    ) {
        val current = state.value
        val activeBatchDepIdsAllProfiles =
            synchronized(lock) {
                (batchItems.values.flatten().map { it.first } +
                    batchAllDeps.values.flatMap { it.second })
                    .toSet()
            }
        val activeBatchDepIdsThisProfile =
            synchronized(lock) {
                (batchItems.values.flatten().filter { it.second == profileId }.map { it.first } +
                    batchAllDeps.values.filter { it.first == profileId }.flatMap { it.second })
                    .toSet()
            }
        val candidatePrevRestore =
            previousDepStates.filter { (depId, _) ->
                depId in current.installed &&
                    current.installed[depId]?.profiles?.get(profileId) == committedDepStates[depId]
            }
        val newDepSet = newlyInstalledDeps.toSet()
        val allUndoCandidates = setOf(targetId) + newDepSet + candidatePrevRestore.keys
        fun reachableFrom(st: AppState, roots: Collection<Pair<String, String?>>): Set<String> {
            val out = mutableSetOf<String>()
            for ((rootId, ver) in roots) {
                out += rootId
                dependencyClosure(st, rootId, ver).forEach { out += it.id }
            }
            return out
        }
        // Build a tentative state with every candidate restored (or off for newly installed deps),
        // then grow the kept set until fixed point so order never affects chains, upgrades or cycles.
        fun stateWithKept(base: AppState, kept: Set<String>): AppState {
            var next = base
            for ((depId, prev) in candidatePrevRestore) {
                if (depId !in next.installed) continue
                val targetState =
                    if (depId in kept) committedDepStates[depId] ?: prev else prev
                next =
                    setProfileMod(
                        next,
                        depId,
                        profileId,
                        on = targetState.on,
                        version = targetState.version,
                        pinned = targetState.pinned,
                    )
            }
            for (depId in newlyInstalledDeps) {
                if (depId !in next.installed) continue
                next = setProfileMod(next, depId, profileId, on = depId in kept)
            }
            return next
        }
        val keptInThisProfile = mutableSetOf<String>()
        var grew = true
        while (grew) {
            grew = false
            val tentative = stateWithKept(current, keptInThisProfile)
            for (depId in candidatePrevRestore.keys + newlyInstalledDeps) {
                if (depId in keptInThisProfile) continue
                if (depId in activeBatchDepIdsThisProfile) {
                    keptInThisProfile += depId
                    grew = true
                    continue
                }
                val preExisting = preExistingDependentsByDep[depId].orEmpty()
                val roots =
                    tentative.installed.keys
                        .filter { otherId ->
                            otherId != targetId &&
                                otherId !in preExisting &&
                                (otherId !in allUndoCandidates || otherId in keptInThisProfile ||
                                    (otherId in candidatePrevRestore &&
                                        candidatePrevRestore.getValue(otherId).on &&
                                        depId in newDepSet)) &&
                                isOn(tentative, otherId, profileId)
                        }
                        .map { it to verOf(tentative, it, profileId) } +
                        activeBatchDepIdsThisProfile.map { it to verOf(tentative, it, profileId) }
                if (depId in reachableFrom(tentative, roots)) {
                    keptInThisProfile += depId
                    grew = true
                }
            }
        }
        if (candidatePrevRestore.isNotEmpty()) {
            change { st ->
                var next = st
                for ((depId, prev) in candidatePrevRestore) {
                    if (depId !in next.installed || depId in keptInThisProfile) continue
                    if (next.installed[depId]?.profiles?.get(profileId) != committedDepStates[depId])
                        continue
                    next =
                        setProfileMod(
                            next,
                            depId,
                            profileId,
                            on = prev.on,
                            version = prev.version,
                            pinned = prev.pinned,
                        )
                }
                next
            }
        }
        val afterRestore = state.value
        val toUninstall = mutableListOf(targetId)
        val toTurnOffOnly = mutableListOf<String>()
        for (depId in newlyInstalledDeps) {
            if (depId in keptInThisProfile) continue
            val usedInOtherProfile =
                afterRestore.profiles.any {
                    it.id != profileId && isOn(afterRestore, depId, it.id)
                }
            if (!usedInOtherProfile && depId !in activeBatchDepIdsAllProfiles) {
                toUninstall += depId
            } else if (depId !in activeBatchDepIdsThisProfile) {
                toTurnOffOnly += depId
            }
        }
        if (toTurnOffOnly.isNotEmpty()) {
            change { st ->
                toTurnOffOnly.fold(st) { acc, depId ->
                    setProfileMod(acc, depId, profileId, on = false)
                }
            }
        }
        uninstallSilently(toUninstall)
    }

    private fun queueAtomic(
        id: String,
        kind: DownloadKind,
        p: String = state.value.profileId,
        targetVersion: String,
        quiet: Boolean = false,
        pinned: Boolean? = null,
    ): Boolean {
        require(kind == DownloadKind.INSTALL || kind == DownloadKind.UPDATE)
        synchronized(lock) {
            val s = state.value
            val (depPlans, allDeps, planError) = resolveDependencyPlan(s, id, targetVersion, p)
            val allDepIds = allDeps.map { it.id }
            if (planError != null) {
                toast(planError)
                return false
            }
            unavailableReasonFor(s, id, targetVersion)?.let {
                toast(it)
                return false
            }
            for (dep in depPlans) {
                unavailableReasonFor(
                        s,
                        dep.id,
                        dep.version,
                        forceDownload = dep.kind == DownloadKind.REPAIR,
                    )
                    ?.let {
                        toast(it)
                        return false
                    }
            }
            val needsNetwork =
                !isVersionStoredLocally(s, id, targetVersion) ||
                    depPlans.any {
                        it.kind == DownloadKind.REPAIR ||
                            !isVersionStoredLocally(s, it.id, it.version)
                    }
            if (needsNetwork && s.connection.kind == ConnectionKind.OFFLINE) return false
            val targetKey = "$id/$targetVersion/$p"
            if (jobs[targetKey]?.isActive == true) return false

            val allItems = depPlans + DepPlan(id, targetVersion, kind)
            val x = s.mod(id)
            val oldVersion = verOf(s, id, p)
            val depIds = depPlans.map { it.id }

            // Fast path when every required artifact is already stored locally.
            if (!needsNetwork) {
                background {
                    val allPresent =
                        diskAwait {
                            allItems.all { io.modStore.hasVersion(it.id, it.version) }
                        }
                    if (!allPresent) {
                        toast("Version $targetVersion is not available")
                        return@background
                    }
                    var conflictMessage: String? = null
                    change { st ->
                        if (
                            st.profiles.none { it.id == p } ||
                                (kind == DownloadKind.UPDATE && id !in st.installed)
                        )
                            return@change st
                        val plannedDepIds = depPlans.map { it.id }.toSet()
                        unplannedDependencyError(st, id, p, allDeps, plannedDepIds)?.let {
                            conflictMessage = it
                            return@change st
                        }
                        for (dep in depPlans) {
                            val existingDep = st.installed[dep.id] ?: continue
                            val existingVer = verOf(st, dep.id, p).orEmpty()
                            val keepExistingVer =
                                !existingDep.fileMissing &&
                                    existingVer.isNotEmpty() &&
                                    compareVersions(existingVer, dep.version) >= 0
                            if (!keepExistingVer && existingVer != dep.version) {
                                if (packManaged(st, dep.id, p)) {
                                    conflictMessage =
                                        "${st.mod(id).name} needs ${st.mod(dep.id).name} ${dep.version}, which is set by the modpack."
                                    return@change st
                                }
                                if (isPinned(st, dep.id, p)) {
                                    conflictMessage =
                                        "${st.mod(id).name} needs ${st.mod(dep.id).name} ${dep.version}, but you keep $existingVer."
                                    return@change st
                                }
                            }
                        }
                        var next = st
                        for (dep in depPlans) {
                            val existingDep = next.installed[dep.id]
                            val wasMissing = existingDep == null
                            val existingVer = verOf(next, dep.id, p).orEmpty()
                            val keepExistingVer =
                                existingDep != null &&
                                    !existingDep.fileMissing &&
                                    existingVer.isNotEmpty() &&
                                    compareVersions(existingVer, dep.version) >= 0
                            val shouldEnable =
                                kind == DownloadKind.INSTALL || (wasMissing && isOn(st, id, p))
                            next =
                                setProfileMod(
                                    next,
                                    dep.id,
                                    p,
                                    on = if (shouldEnable) true else null,
                                    version = if (keepExistingVer) existingVer else dep.version,
                                )
                        }
                        if (kind == DownloadKind.INSTALL) {
                            for (depId in allDepIds) {
                                if (depId in next.installed && !isOn(next, depId, p))
                                    next = setProfileMod(next, depId, p, on = true)
                            }
                        }
                        setProfileMod(
                            next,
                            id,
                            p,
                            on = if (kind == DownloadKind.INSTALL) true else null,
                            version = targetVersion,
                            pinned = pinned,
                        )
                    }
                    conflictMessage?.let {
                        toast(it)
                        return@background
                    }
                    applyAndSave(
                        allowLoader = kind == DownloadKind.INSTALL && p == state.value.profileId
                    )
                }
                return true
            }

            if (depPlans.isNotEmpty() && !quiet && kind == DownloadKind.INSTALL) {
                val depNames = depPlans.joinToString(" and ") { s.mod(it.id).name }
                val verb =
                    if (depPlans.size == 1 && depPlans[0].kind == DownloadKind.INSTALL)
                        "Installing both."
                    else "Installing them."
                toast("${x.name} needs $depNames. $verb")
            }
            val downloadItems =
                allItems.filter {
                    it.id == id ||
                        it.kind == DownloadKind.REPAIR ||
                        !isVersionStoredLocally(s, it.id, it.version)
                }
            val newDownloads =
                downloadItems.map { item ->
                    Download(
                        item.id,
                        item.kind,
                        p,
                        item.version,
                        quiet = if (item.id == id) quiet else true,
                        withDependencies = if (item.id == id) depIds else emptyList(),
                        pinned = if (item.id == id) pinned else null,
                        atomic = true,
                    )
                }
            val downloadTriples = newDownloads.map { Triple(it.id, it.profile, it.version) }.toSet()
            change { st ->
                val activeOther =
                    st.downloads
                        .filter {
                            it.error == null &&
                                it.percent < 100 &&
                                Triple(it.id, it.profile, it.version) in downloadTriples &&
                                isRowUsedByOtherBatch(
                                    Triple(it.id, it.profile, it.version),
                                    targetKey,
                                )
                        }
                        .map { Triple(it.id, it.profile, it.version) }
                        .toSet()
                val toAdd =
                    newDownloads.filter { Triple(it.id, it.profile, it.version) !in activeOther }
                val toReplace = toAdd.map { Triple(it.id, it.profile, it.version) }.toSet()
                st.copy(
                    downloads =
                        st.downloads.filterNot {
                            Triple(it.id, it.profile, it.version) in toReplace
                        } + toAdd
                )
            }
            val job =
                worker.launch(start = CoroutineStart.LAZY) {
                    val failures = java.util.concurrent.ConcurrentHashMap<String, Throwable>()
                    try {
                        coroutineScope {
                            allItems
                                .map { item ->
                                    async {
                                        try {
                                            ensureStored(
                                                item.id,
                                                item.version,
                                                state.value.mod(item.id),
                                                forceDownload = item.kind == DownloadKind.REPAIR,
                                            )
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            failures[item.id] = e
                                            change { st ->
                                                st.copy(
                                                    downloads =
                                                        st.downloads.map { d ->
                                                            if (
                                                                d.id == item.id &&
                                                                    d.profile == p &&
                                                                    d.version == item.version
                                                            )
                                                                d.copy(
                                                                    error =
                                                                        "Download failed. Retry when you have a connection."
                                                                )
                                                            else d
                                                        }
                                                )
                                            }
                                            io.logger.error("download", e)
                                        }
                                    }
                                }
                                .awaitAll()
                        }
                        ensureActive()
                        if (failures.isNotEmpty()) {
                            val failedDep = depPlans.firstOrNull { failures.containsKey(it.id) }
                            val removableDeps =
                                depPlans
                                    .filter { !failures.containsKey(it.id) }
                                    .map { Triple(it.id, p, it.version) }
                                    .filter { !isRowUsedByOtherBatch(it, targetKey) }
                                    .toSet()
                            if (failedDep != null) {
                                val depName = state.value.mod(failedDep.id).name
                                change { st ->
                                    st.copy(
                                        downloads =
                                            st.downloads
                                                .filterNot {
                                                    Triple(it.id, it.profile, it.version) in
                                                        removableDeps
                                                }
                                                .map { d ->
                                                    if (
                                                        d.id == id &&
                                                            d.profile == p &&
                                                            d.version == targetVersion &&
                                                            d.error == null
                                                    )
                                                        d.copy(
                                                            error =
                                                                "Required mod $depName failed to download."
                                                        )
                                                    else d
                                                }
                                    )
                                }
                                if (kind == DownloadKind.UPDATE && oldVersion != null)
                                    toast(
                                        "Kept ${x.name} on $oldVersion: required mod $depName failed to download."
                                    )
                                else
                                    toast(
                                        "Could not install ${x.name}: required mod $depName failed to download."
                                    )
                            } else {
                                if (removableDeps.isNotEmpty()) {
                                    change { st ->
                                        st.copy(
                                            downloads =
                                                st.downloads.filterNot {
                                                    Triple(it.id, it.profile, it.version) in
                                                        removableDeps
                                                }
                                        )
                                    }
                                }
                                toast("Could not download ${x.name}.")
                            }
                            return@launch
                        }
                        var finished = false
                        var commitConflict: String? = null
                        val committedNewDeps = mutableListOf<String>()
                        val committedPrevDeps = mutableMapOf<String, ProfileMod>()
                        val committedAfterDeps = mutableMapOf<String, ProfileMod>()
                        val preExistingDepUsers = mutableMapOf<String, Set<String>>()
                        change { st ->
                            if (
                                st.profiles.none { it.id == p } ||
                                    (kind == DownloadKind.UPDATE && id !in st.installed)
                            ) {
                                return@change st.copy(
                                    downloads =
                                        st.downloads.map { d ->
                                            if (
                                                Triple(d.id, d.profile, d.version) in
                                                    downloadTriples
                                            )
                                                d.copy(percent = 100)
                                            else d
                                        }
                                )
                            }
                            fun abortWith(message: String): AppState {
                                commitConflict = message
                                return st.copy(
                                    downloads =
                                        st.downloads.filterNot { d ->
                                            Triple(d.id, d.profile, d.version) in downloadTriples &&
                                                !isRowUsedByOtherBatch(
                                                    Triple(d.id, d.profile, d.version),
                                                    targetKey,
                                                )
                                        }
                                )
                            }
                            val plannedDepIds = depPlans.map { it.id }.toSet()
                            unplannedDependencyError(st, id, p, allDeps, plannedDepIds)?.let {
                                return@change abortWith(it)
                            }
                            for (dep in depPlans) {
                                val existingDep = st.installed[dep.id] ?: continue
                                val existingVer = verOf(st, dep.id, p).orEmpty()
                                val keepExistingVer =
                                    !existingDep.fileMissing &&
                                        existingVer.isNotEmpty() &&
                                        compareVersions(existingVer, dep.version) >= 0
                                if (!keepExistingVer && existingVer != dep.version) {
                                    if (packManaged(st, dep.id, p)) {
                                        return@change abortWith(
                                            "${st.mod(id).name} needs ${st.mod(dep.id).name} ${dep.version}, which is set by the modpack."
                                        )
                                    }
                                    if (isPinned(st, dep.id, p)) {
                                        return@change abortWith(
                                            "${st.mod(id).name} needs ${st.mod(dep.id).name} ${dep.version}, but you keep $existingVer."
                                        )
                                    }
                                }
                            }
                            finished = true
                            committedNewDeps.clear()
                            committedPrevDeps.clear()
                            committedAfterDeps.clear()
                            preExistingDepUsers.clear()
                            for (depId in allDepIds) {
                                preExistingDepUsers[depId] =
                                    st.installed.keys
                                        .filter { otherId ->
                                            otherId != id &&
                                                isOn(st, otherId, p) &&
                                                dependencyClosure(
                                                        st,
                                                        otherId,
                                                        verOf(st, otherId, p),
                                                    )
                                                    .any { it.id == depId }
                                        }
                                        .toSet()
                            }
                            var next = st
                            for (dep in depPlans) {
                                val existingDep = next.installed[dep.id]
                                val wasMissing = existingDep == null
                                val existingVer = verOf(next, dep.id, p).orEmpty()
                                val keepExistingVer =
                                    existingDep != null &&
                                        !existingDep.fileMissing &&
                                        existingVer.isNotEmpty() &&
                                        compareVersions(existingVer, dep.version) >= 0
                                if (wasMissing) committedNewDeps += dep.id
                                else {
                                    val prev =
                                        existingDep.profiles[p]
                                            ?: ProfileMod(false, existingDep.defaultVersion)
                                    committedPrevDeps.putIfAbsent(dep.id, prev)
                                }
                                val shouldEnable =
                                    kind == DownloadKind.INSTALL ||
                                        (wasMissing && isOn(st, id, p))
                                val chosenVersion = if (keepExistingVer) existingVer else dep.version
                                val baseDep =
                                    existingDep
                                        ?: InstalledMod(
                                            dep.id,
                                            versions = setOf(chosenVersion),
                                            defaultVersion = chosenVersion,
                                            profiles =
                                                next.profiles.associate {
                                                    it.id to ProfileMod(false, chosenVersion)
                                                },
                                        )
                                next =
                                    setProfileMod(
                                        next.copy(
                                            installed =
                                                next.installed +
                                                    (dep.id to baseDep.copy(fileMissing = false))
                                        ),
                                        dep.id,
                                        p,
                                        on = if (shouldEnable) true else null,
                                        version = chosenVersion,
                                    )
                                if (!wasMissing) {
                                    next.installed[dep.id]?.profiles?.get(p)?.let {
                                        committedAfterDeps[dep.id] = it
                                    }
                                }
                            }
                            if (kind == DownloadKind.INSTALL) {
                                for (depId in allDepIds) {
                                    val existing = next.installed[depId]
                                    if (existing != null && !isOn(next, depId, p)) {
                                        val prev =
                                            existing.profiles[p]
                                                ?: ProfileMod(false, existing.defaultVersion)
                                        committedPrevDeps.putIfAbsent(depId, prev)
                                        next = setProfileMod(next, depId, p, on = true)
                                        next.installed[depId]?.profiles?.get(p)?.let {
                                            committedAfterDeps[depId] = it
                                        }
                                    }
                                }
                            }
                            next =
                                if (kind == DownloadKind.UPDATE) {
                                    setProfileMod(
                                        next,
                                        id,
                                        p,
                                        version = targetVersion,
                                        pinned = pinned,
                                    )
                                } else {
                                    val old = next.installed[id]
                                    val m =
                                        old
                                            ?: InstalledMod(
                                                id,
                                                versions = setOf(targetVersion),
                                                defaultVersion = targetVersion,
                                                profiles =
                                                    next.profiles.associate {
                                                        it.id to ProfileMod(false, targetVersion)
                                                    },
                                            )
                                    setProfileMod(
                                        next.copy(
                                            installed =
                                                next.installed +
                                                    (id to m.copy(fileMissing = false))
                                        ),
                                        id,
                                        p,
                                        on = true,
                                        version = targetVersion,
                                        pinned = pinned,
                                    )
                                }
                            next.copy(
                                downloads =
                                    next.downloads.map { d ->
                                        if (
                                            Triple(d.id, d.profile, d.version) in downloadTriples
                                        )
                                            d.copy(percent = 100)
                                        else d
                                    }
                            )
                        }
                        commitConflict?.let {
                            toast(it)
                            return@launch
                        }
                        if (finished && !quiet) {
                            if (kind == DownloadKind.UPDATE)
                                toast(
                                    "Updated ${x.name} to $targetVersion",
                                    "What's new",
                                    UiAction("openMod", id, "new"),
                                )
                            else {
                                val undoNewDeps = committedNewDeps.toList()
                                val undoPrevDeps = committedPrevDeps.toMap()
                                val undoAfterDeps = committedAfterDeps.toMap()
                                val undoPreExisting = preExistingDepUsers.toMap()
                                toast(
                                    "Installed ${x.name} and turned it on in ${state.value.profile(p).name}",
                                    "Undo",
                                    undo = {
                                        undoAtomicInstall(
                                            id,
                                            p,
                                            undoNewDeps,
                                            undoPrevDeps,
                                            undoAfterDeps,
                                            undoPreExisting,
                                        )
                                    },
                                )
                            }
                        }
                        applyAndSave(
                            allowLoader =
                                kind == DownloadKind.INSTALL && p == state.value.profileId
                        )
                    } catch (e: CancellationException) {
                        throw e
                    }
                }
            jobs[targetKey] = job
            batchItems[targetKey] = downloadTriples
            batchAllDeps[targetKey] = p to allDepIds.toSet()
            job.invokeOnCompletion { cause ->
                synchronized(lock) {
                    if (jobs[targetKey] === job) {
                        jobs.remove(targetKey)
                        batchItems.remove(targetKey)
                        batchAllDeps.remove(targetKey)
                        if (cause is CancellationException) {
                            val removedRows =
                                downloadTriples
                                    .filter { !isRowUsedByOtherBatch(it, targetKey) }
                                    .toSet()
                            if (removedRows.isNotEmpty()) {
                                change { st ->
                                    st.copy(
                                        downloads =
                                            st.downloads.filterNot {
                                                Triple(it.id, it.profile, it.version) in removedRows
                                            }
                                    )
                                }
                            }
                        }
                    }
                }
            }
            job.start()
            return true
        }
    }

    fun install(id: String, quiet: Boolean = false) {
        val s = state.value
        if (s.connection.kind == ConnectionKind.OFFLINE) return
        val version =
            availableVersion(s, id)
                ?: run {
                    toast("No version of ${s.mod(id).name} is available")
                    return
                }
        queueAtomic(id, DownloadKind.INSTALL, s.profileId, version.version, quiet = quiet)
    }

    fun update(id: String) {
        val s = state.value
        if (s.connection.kind == ConnectionKind.OFFLINE) return
        val version =
            availableVersion(s, id)?.version
                ?: run {
                    toast("No version of ${s.mod(id).name} is available")
                    return
                }
        queueAtomic(id, DownloadKind.UPDATE, s.profileId, version, quiet = false, pinned = false)
    }

    fun updateAll() {
        updates(state.value).forEach(::update)
    }

    fun setPinned(id: String, pinned: Boolean, p: String = state.value.profileId) {
        val s = state.value
        val installed = s.installed[id] ?: return
        if (installed.source == ModSource.LOCAL || packManaged(s, id, p)) return
        if (isPinned(s, id, p) == pinned) return
        change { setProfileMod(it, id, p, pinned = pinned) }
        disk { io.persistence?.save(state.value) }
        val name = s.mod(id).name
        val ver = verOf(s, id, p).orEmpty()
        val suffix =
            if (s.settings.bool("showProfiles") && s.profiles.size > 1)
                " in ${s.profile(p).name}"
            else ""
        toast(
            if (pinned) "Keeping $name $ver$suffix"
            else "$name will be included in updates$suffix"
        )
    }

    /** Reads the registry and every followed modpack, then says what has an update. */
    fun lookForUpdates() {
        refreshRegistry(announce = true)
    }

    fun paletteToggle(id: String) {
        toggle(id)
        val s = state.value
        toast(
            "${s.mod(id).name} is ${if(isOn(s,id))"on" else "off"}" +
                if (s.settings.bool("showProfiles") && s.profiles.size > 1)
                    " in ${s.profile().name}"
                else ""
        )
    }

    fun cancelDownload(id: String) {
        val rowsToRemove = mutableSetOf<Triple<String, String, String>>()
        synchronized(lock) {
            val matchingBatches =
                batchItems.entries
                    .filter { (targetKey, items) ->
                        targetKey.startsWith("$id/") || items.any { it.first == id }
                    }
                    .map { it.key to it.value }
            for ((targetKey, items) in matchingBatches) {
                batchItems.remove(targetKey)
                batchAllDeps.remove(targetKey)
                jobs.remove(targetKey)?.cancel()
                for (item in items) {
                    if (!isRowUsedByOtherBatch(item, targetKey)) rowsToRemove += item
                    val transferKey = "${item.first}/${item.third}"
                    if (!isTransferUsedByOtherBatch(transferKey, targetKey)) {
                        transfers[transferKey]?.cancel()
                    }
                }
            }
            transfers
                .filterKeys { it.startsWith("$id/") }
                .forEach { (k, t) ->
                    if (!isTransferUsedByOtherBatch(k, "")) t.cancel()
                }
            jobs.filterKeys { it.startsWith("$id/") }.values.toList().forEach { it.cancel() }
        }
        change { st ->
            st.copy(
                downloads =
                    st.downloads.filterNot { d ->
                        d.id == id || Triple(d.id, d.profile, d.version) in rowsToRemove
                    }
            )
        }
    }

    fun clearFinished() {
        change { it.copy(downloads = it.downloads.filter { it.percent < 100 && it.error == null }) }
    }

    fun setOn(ids: List<String>, on: Boolean, p: String = state.value.profileId) {
        val before = state.value
        change { s -> ids.fold(s) { acc, id -> setProfileMod(acc, id, p, on) } }
        if (ids.size > 1)
            toast(
                "${if(on)"Turned on" else "Turned off"} ${ids.size} mods",
                "Undo",
                undo = {
                    change { s ->
                        ids.fold(s) { acc, id -> setProfileMod(acc, id, p, isOn(before, id, p)) }
                    }
                    applyAndSave()
                },
            )
        applyAndSave(allowLoader = on && p == state.value.profileId)
    }

    fun toggle(id: String, p: String = state.value.profileId) =
        setOn(listOf(id), !isOn(state.value, id, p), p)

    private fun uninstallSilently(ids: List<String>) {
        io.modStore.protect(ids.toSet())
        val keepForRemoval = state.value.installed.filterKeys { it in ids }
        ids.forEach(::cancelDownload)
        change { it.copy(installed = it.installed - ids.toSet()) }
        disk {
            try {
                io.modStore.remove(ids)
            } catch (e: Exception) {
                change {
                    it.copy(
                        installed = it.installed + keepForRemoval,
                        toasts = it.toasts.filterNot { t -> t.text.startsWith("Uninstalled ") },
                    )
                }
                io.logger.error("uninstall", e)
                toast(
                    "Could not uninstall the selected mods. They are still in your Library.",
                    "Retry",
                    undo = { uninstall(ids) },
                )
            }
        }
        applyAndSave()
    }

    fun uninstall(ids: List<String>) {
        if (ids.isEmpty()) return
        val s = state.value
        val keep = s.installed.filterKeys { it in ids }
        val where =
            if (ids.size == 1 && s.settings.bool("showProfiles") && s.profiles.size > 1)
                usedIn(s, ids[0])
            else emptyList()
        uninstallSilently(ids)
        val text =
            if (ids.size == 1)
                "Uninstalled ${s.mod(ids[0]).name}" +
                    (if (where.isNotEmpty()) ". It was on in ${where.joinToString(" and ")}"
                    else "")
            else
                "Uninstalled ${ids.size} mods" +
                    (if (s.settings.bool("showProfiles") && s.profiles.size > 1)
                        " from all profiles"
                    else "")
        toast(text, "Undo", ms = 8000, undo = { restoreRemoved(ids, keep) })
    }

    private fun restoreRemoved(ids: List<String>, keep: Map<String, InstalledMod>) {
        disk {
            try {
                for (m in keep.values) for (v in m.versions) require(
                    io.modStore.hasVersion(m.id, v)
                ) {
                    "Stored files are missing for ${m.id}."
                }
                io.modStore.restore(ids)
                change { it.copy(installed = it.installed + keep) }
                applyAndSave()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                io.logger.error("restore", e)
                toast(
                    "Could not restore the selected mods. Their files have been kept.",
                    "Retry",
                    undo = { restoreRemoved(ids, keep) },
                )
            }
        }
    }

    fun changeVersion(id: String, version: String, p: String = state.value.profileId) {
        val s = state.value
        if (verOf(s, id, p) == version) return
        if (
            s.mod(id).versions.none { it.version == version } &&
                version !in s.installed[id]?.versions.orEmpty()
        ) {
            toast("Version $version is not available")
            return
        }
        val avail = availableVersion(s, id)?.version
        val isDowngrade = avail != null && compareVersions(version, avail) < 0
        if (queueAtomic(id, DownloadKind.UPDATE, p, version, quiet = true, pinned = isDowngrade)) {
            toast(
                "Changing ${s.mod(id).name} to $version" +
                    (if (isDowngrade) " (version kept)" else "") +
                    if (s.settings.bool("showProfiles") && s.profiles.size > 1)
                        " in ${s.profile(p).name}"
                    else ""
            )
        }
    }

    fun repair(id: String, fromProblem: Boolean = false) {
        queue(
            id,
            if (fromProblem) DownloadKind.REPAIRPROBLEM else DownloadKind.REPAIR,
            version = verOf(state.value, id),
        )
    }

    fun useProfile(id: String) {
        if (state.value.trouble != null) {
            toast(
                "Finish or stop the broken-mod test before you change the profile.",
                "Show the test",
                UiAction("trouble"),
            )
            return
        }
        if (state.value.profiles.none { it.id == id }) return
        change { it.copy(profileId = id) }
        applyAndSave()
    }

    @JvmOverloads
    fun newProfile(
        name: String = "",
        copyCurrent: Boolean =
            state.value.settings.general["newFrom"]?.content != "With all mods off",
        ownSettings: Boolean = state.value.settings.bool("ownSettings"),
        activate: Boolean = true,
    ): String {
        val id = java.util.UUID.randomUUID().toString()
        val from = state.value.profileId
        if (activate && state.value.trouble != null) stopBrokenModTest()
        val p = Profile(id, uniqueProfileName(state.value, name.trim().ifEmpty { "New profile" }))
        change { s ->
            s.copy(
                profiles = s.profiles + p,
                profileId = if (activate) id else s.profileId,
                installed =
                    s.installed.mapValues { (_, m) ->
                        m.copy(
                            profiles =
                                m.profiles +
                                    (id to
                                        ProfileMod(
                                            copyCurrent && (m.profiles[from]?.on == true),
                                            if (copyCurrent)
                                                m.profiles[from]?.version ?: m.defaultVersion
                                            else m.defaultVersion,
                                            copyCurrent && (m.profiles[from]?.pinned == true),
                                        ))
                        )
                    },
                settings =
                    s.settings.copy(
                        overrides =
                            s.settings.overrides +
                                (id to
                                    ((if (copyCurrent) s.settings.overrides[from].orEmpty()
                                    else emptyMap()) +
                                        ("ownSettingsP" to JsonPrimitive(ownSettings))))
                    ),
            )
        }
        toast("Made the profile ${shortName(p.name)}")
        if (activate) applyAndSave() else saveSettings()
        return id
    }

    fun copyProfile(id: String): String {
        if (state.value.trouble != null) stopBrokenModTest()
        val s = state.value
        val p = s.profile(id)
        val new = java.util.UUID.randomUUID().toString()
        val name = uniqueProfileName(s, p.name + " copy")
        change {
            it.copy(
                profiles = it.profiles + Profile(new, name),
                profileId = new,
                installed =
                    it.installed.mapValues { (_, m) ->
                        m.copy(
                            profiles =
                                m.profiles +
                                    (new to (m.profiles[id] ?: ProfileMod(false, m.defaultVersion)))
                        )
                    },
                settings =
                    it.settings.copy(
                        overrides =
                            it.settings.overrides + (new to it.settings.overrides[id].orEmpty())
                    ),
            )
        }
        toast("Made $name")
        applyAndSave()
        return new
    }

    fun renameProfile(id: String, name: String) {
        change {
            it.copy(
                profiles =
                    it.profiles.map { p ->
                        if (p.id == id && name.isNotBlank())
                            p.copy(name = uniqueProfileName(it, name, except = id))
                        else p
                    }
            )
        }
    }

    /** Moves the profile [id] to [index] in the sidebar's order. */
    fun moveProfile(id: String, index: Int) {
        change { s ->
            val p = s.profiles.find { it.id == id } ?: return@change s
            val rest = s.profiles - p
            s.copy(profiles = rest.toMutableList().apply { add(index.coerceIn(0, rest.size), p) })
        }
    }

    /**
     * Sets the address that [profileId] reads pack updates from. A profile that does not come from a
     * pack starts to follow one: the pack's next update adds its mods. A blank address stops it.
     */
    fun setPackAddress(profileId: String, address: String) {
        val url = address.trim().ifEmpty { null }
        change { s ->
            s.copy(
                profiles =
                    s.profiles.map { p ->
                        if (p.id != profileId) p
                        else
                            p.copy(
                                pack =
                                    (p.pack ?: PackInfo(by = "", version = ADDRESS_ONLY_VERSION))
                                        .copy(followAddress = url, nextVersion = null)
                            )
                    }
            )
        }
        saveSettings()
        if (url == null) toast("${shortName(state.value.profile(profileId).name)} no longer reads pack updates.")
        else {
            toast("${shortName(state.value.profile(profileId).name)} reads pack updates from the new address.")
            worker.launch {
                try {
                    checkPackUpdate(state.value.profile(profileId))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    io.logger.error("pack address", e)
                    toast("Could not read a modpack at this address. Check the address, or ask the person who shared the pack.")
                }
            }
        }
    }

    fun deleteProfile(id: String) {
        if (id == "default") return
        if (state.value.trouble != null) stopBrokenModTest()
        val s = state.value
        val p = s.profile(id)
        val index = s.profiles.indexOf(p)
        val wasInUse = s.profileId == id
        change {
            it.copy(
                profiles = it.profiles - p,
                profileId = if (it.profileId == id) "default" else it.profileId,
            )
        }
        toast(
            "Deleted the profile ${p.name}. Its mods stay installed.",
            "Undo",
            undo = {
                change { st ->
                    if (st.profiles.any { it.id == id }) st
                    else
                        st.copy(
                            profiles =
                                st.profiles.toMutableList().apply {
                                    // The name may have been used again since the delete.
                                    add(index.coerceAtMost(size), p.copy(name = uniqueProfileName(st, p.name)))
                                },
                            // A profile that was in use is in use again, and its mods go back
                            // into the game folder. Not during a broken-mod test.
                            profileId = if (wasInUse && st.trouble == null) id else st.profileId,
                        )
                }
                applyAndSave()
            },
        )
        worker.launch {
            delay(7000)
            change { st ->
                if (st.profiles.any { it.id == id }) st
                else
                    st.copy(
                        installed =
                            st.installed.mapValues { (_, m) -> m.copy(profiles = m.profiles - id) },
                        settings = st.settings.copy(overrides = st.settings.overrides - id),
                    )
            }
        }
        if (wasInUse) applyAndSave() else saveSettings()
    }

    private fun saveSettings() {
        if (io.persistence == null) background { io.settingsFile.write(state.value.settings) }
    }

    private var gamePathRevision = 0L

    fun setSetting(key: String, value: JsonPrimitive, profile: String? = null) {
        if (key == "gamePath") {
            val revision =
                synchronized(lock) {
                    gamePathRevision++
                    change { nnomm.core.settings.setSetting(it, key, value, profile) }
                    gamePathRevision
                }
            saveSettings()
            background {
                val game =
                    if (value.content.isBlank()) GameInfo()
                    else io.gameFolder.inspect(value.content)
                synchronized(lock) {
                    if (revision == gamePathRevision) change { it.copy(game = game) }
                }
            }
        } else {
            change { nnomm.core.settings.setSetting(it, key, value, profile) }
            saveSettings()
        }
    }

    fun ovset(key: String, p: String = state.value.profileId) {
        change { nnomm.core.settings.ovset(it, key, p) }
        saveSettings()
    }

    fun ovreset(key: String, p: String = state.value.profileId) {
        change { nnomm.core.settings.ovreset(it, key, p) }
        saveSettings()
    }

    fun ovclear(p: String = state.value.profileId) {
        change { nnomm.core.settings.ovclear(it, p) }
        saveSettings()
    }

    /** Closes the running game, like Stop in Steam. */
    fun stopGame() {
        if (!state.value.gameRunning) return
        val closing = toast("Closing Nuclear Option…", ms = 15_000)
        background {
            val stopped =
                try {
                    io.launcher.stop()
                } finally {
                    dismissToast(closing)
                }
            if (stopped) toast("Closed Nuclear Option.")
            else toast("Could not close Nuclear Option. Close it in the game or in Task Manager.")
        }
    }

    fun play(withoutMods: Boolean = false) {
        val s = state.value
        if (s.gameRunning || s.gameStarting) return
        if (s.game.folder == null || s.game.folderMissing) {
            toast("Choose the game folder in Settings first.")
            return
        }
        change { it.copy(gameStarting = true) }
        toast(
            if (withoutMods) "Starting Nuclear Option without mods. Your profile stays as it is."
            else "Starting Nuclear Option with ${onCount(s)} mods",
            ms = 4000,
        )
        background {
            var applying = !withoutMods
            try {
                diskAwait {
                    val toApply =
                        if (withoutMods) null
                        else
                            synchronized(lock) {
                                val current = state.value
                                val needsApply =
                                    resolvedPlan(current) != appliedPlan ||
                                        (onCount(current) > 0 &&
                                            (current.game.loaderRecoveryPending ||
                                                !current.game.loaderPresent ||
                                                (!current.game.loaderComplete &&
                                                    current.game.loaderResumeAllowed)))
                                if (needsApply) {
                                    appliedPlan = null
                                    current
                                } else null
                            }
                    if (toApply != null) prepareGameFolder(toApply)
                    applying = false
                    val current = state.value
                    current.game.folder?.let {
                        io.gameFolder.setConsole(
                            it,
                            current.settings.bool("console", current.profileId),
                        )
                    }
                    io.launcher.start(current, withoutMods)
                }
                delay(60000)
                if (state.value.gameStarting && !state.value.gameRunning)
                    toast("Nuclear Option did not start. Try Play again.")
                change { it.copy(gameStarting = false) }
            } catch (e: Exception) {
                change { it.copy(gameStarting = false) }
                if (e is CancellationException) throw e
                io.logger.error("play", e)
                if (e is LoaderInstallFailure) {
                    toast(
                        "Could not install the mod loader. ${loaderFailureHelp(e.cause ?: e)}",
                        "Retry",
                        ms = 30000,
                        undo = { play(withoutMods) },
                    )
                    return@background
                }
                val failures =
                    if (applying) io.gameFolder.applyProblems?.value.orEmpty() else emptyMap()
                val failedProfile = state.value.profileId
                val reason =
                    failures.values.distinct().joinToString(" ").ifBlank {
                        if (applying)
                            "Some changes are pending. Retry or take over existing mods before Play."
                        else
                            when {
                                generateSequence<Throwable>(e) { it.cause }
                                    .take(12)
                                    .any { it is DoorstopSettingsFailure } -> loaderFailureHelp(e)
                                e.message == "Nuclear Option is already running." ->
                                    "Nuclear Option is already running."
                                else -> "Check that the game is installed and try Play again."
                            }
                    }
                toast(
                    "Nuclear Option did not start. $reason",
                    "Retry",
                    ms = 30000,
                    undo = { play(withoutMods) },
                )
                val turnOff = failures.filterValues { !it.contains("same game folder name") }.keys
                if (turnOff.isNotEmpty())
                    toast(
                        "Turn off the mods with failed changes to continue with the other mods.",
                        "Turn off",
                        ms = 30000,
                        undo = { setOn(turnOff.toList(), false, failedProfile) },
                    )
            }
        }
    }

    fun gameClosed() {
        change { it.copy(gameRunning = io.launcher.running.value) }
    }

    fun startBrokenModTest() {
        if (state.value.trouble != null) return
        if (io.persistence == null) {
            change { startTrouble(it) }
            applyAndSave()
        } else
            disk {
                if (state.value.trouble != null) return@disk
                val next = startTrouble(state.value)
                // Save the original set and session before publishing temporary switches.
                io.persistence.save(next)
                change { next }
                prepareGameFolder(next)
            }
    }

    fun answerBrokenModTest(stillThere: Boolean) {
        change { troubleAnswer(it, stillThere) }
        if (state.value.trouble?.phase == TroublePhase.INCONCLUSIVE)
            toast(
                "These mods need each other, so the test cannot split them: " +
                    state.value.trouble!!.suspects.joinToString { state.value.mod(it).name },
                ms = 30000,
            )
        applyAndSave()
    }

    fun stopBrokenModTest() {
        change { restoreTrouble(it) }
        toast("Your mods are on again, as before")
        applyAndSave()
    }

    fun endBrokenModTest(choice: TroubleChoice = TroubleChoice.OFF) {
        val t = state.value.trouble ?: return
        val id = t.found
        change { restoreTrouble(it) }
        if (id != null && choice == TroubleChoice.OFF) setOn(listOf(id), false, t.profile)
        if (id == null) return
        if (choice == TroubleChoice.KEEP) setOn(listOf(id), true, t.profile)
        if (choice == TroubleChoice.REMOVE) uninstall(listOf(id))
        else
            toast(
                if (choice == TroubleChoice.OFF) "${state.value.mod(id).name} stays off"
                else "${state.value.mod(id).name} is on again"
            )
    }

    fun closeBrokenModTest() {
        if (state.value.trouble?.phase == TroublePhase.INCONCLUSIVE) {
            stopBrokenModTest()
            return
        }
        if (state.value.trouble?.phase == TroublePhase.NOMOD) change { it.copy(trouble = null) }
        else if (state.value.trouble?.phase == TroublePhase.FOUND) endBrokenModTest()
    }

    fun importPack(
        pack: Pack,
        mode: ImportMode = ImportMode.NEW,
        keep: Map<String, String> = emptyMap(),
        newProfileId: String = java.util.UUID.randomUUID().toString(),
        packSettings: SettingsValues? = null,
        /** Mods from the pack's own files that the player chose to include: on in the imported profile. */
        includedLocals: List<String> = emptyList(),
        /** The profile that ADD puts the mods in. It does not need to be the profile in use. */
        addTo: String = state.value.profileId,
    ) {
        if (state.value.connection.kind == ConnectionKind.OFFLINE) {
            toast("Needs a connection")
            return
        }
        if (state.value.trouble != null) stopBrokenModTest()
        val rows =
            importRows(state.value, pack, mode, if (mode == ImportMode.ADD) addTo else state.value.profileId).filterNot {
                it.local ||
                    it.kind == PackKind.UNAVAILABLE ||
                    (it.packVersion == null && it.kind != PackKind.SAME)
            }
        if (mode == ImportMode.NEW) {
            val id = newProfileId
            change {
                it.copy(
                    profiles =
                        it.profiles +
                            Profile(
                                id,
                                uniqueProfileName(it, pack.name.trim().ifEmpty { "Modpack" }),
                                PackInfo(
                                    pack.by,
                                    pack.version,
                                    mods = rows.map { it.id },
                                    followAddress = pack.followAddress,
                                    memberVersions =
                                        rows
                                            .mapNotNull { row ->
                                                row.packVersion?.let { row.id to it }
                                            }
                                            .toMap(),
                                ),
                            ),
                    profileId = id,
                    settings =
                        if (packSettings == null) it.settings
                        else
                            it.settings.copy(
                                overrides =
                                    it.settings.overrides +
                                        (id to
                                            (packSettings.general +
                                                ("ownSettingsP" to JsonPrimitive(true))))
                            ),
                )
            }
        }
        val target = if (mode == ImportMode.NEW) newProfileId else addTo
        val included = includedLocals.filter { it in state.value.installed }
        if (included.isNotEmpty()) {
            change { s -> included.fold(s) { acc, id -> setProfileMod(acc, id, target, true) } }
            applyAndSave(allowLoader = true)
        }
        var n = 0
        // A new profile may have got " (2)": messages name the profile that was made.
        // Pack names come from file names and can be very long; a message shows the start.
        val label = shortName(if (mode == ImportMode.NEW) state.value.profile(newProfileId).name else pack.name)
        val into = if (mode == ImportMode.ADD && addTo != state.value.profileId) " into ${shortName(state.value.profile(addTo).name)}" else ""
        val queued = mutableListOf<Pair<String, String>>()
        rows.forEach { r ->
            if (r.kind == PackKind.ADD) {
                queue(r.id, DownloadKind.INSTALL, target, version = r.packVersion, quiet = true)
                r.packVersion?.let { queued += r.id to it }
                n++
            } else {
                if (r.kind == PackKind.SAME && r.packVersion != null) {
                    // The profile gets the version the preview showed: the pack's, or yours when the
                    // registry no longer has the pack's. setOn would keep the profile's own version.
                    change { setProfileMod(it, r.id, target, true, r.packVersion) }
                    applyAndSave(allowLoader = true)
                } else setOn(listOf(r.id), true, target)
                if (
                    r.kind == PackKind.UP ||
                        r.kind == PackKind.OTHER ||
                        (r.kind == PackKind.CONFLICT && keep[r.id] == "pack")
                ) {
                    queue(r.id, DownloadKind.UPDATE, target, version = r.packVersion, quiet = true)
                    r.packVersion?.let { queued += r.id to it }
                    n++
                }
            }
        }
        if (n == 0) {
            toast("Imported ${label}${into}")
            return
        }
        toast(
            "Importing ${label}${into}: ${plural(n, "download", "downloads")}. They fill in in the Library as they finish.",
            ms = 8000,
        )
        // One message when every download of this import has ended and the game folder is updated.
        val profile = target
        val waiting = synchronized(lock) { queued.mapNotNull { (id, v) -> jobs["$id/$v/$profile"] } }
        worker.launch {
            waiting.joinAll()
            runCatching { diskAwait {} }
            val s = state.value
            val done = queued.count { (id, v) -> s.installed[id]?.versions?.contains(v) == true }
            val failed =
                queued.count { (id, v) -> s.downloads.any { d -> d.id == id && d.version == v && d.profile == profile && d.error != null } }
            val cancelled = queued.size - done - failed
            toast(
                if (done == queued.size) "${label} is ready: ${plural(done, "mod", "mods")} installed."
                else
                    "${label}: ${done} of ${plural(queued.size, "mod", "mods")} installed." +
                        (if (failed > 0) " ${plural(failed, "download", "downloads")} failed. Open Downloads in the sidebar to retry." else "") +
                        (if (cancelled > 0) " ${plural(cancelled, "download was", "downloads were")} cancelled." else ""),
            )
        }
    }

    /**
     * Keep the profile, its mods and their versions, but the pack no longer controls them: no pack
     * updates, and the player can update and change the versions of its mods.
     */
    fun stopFollowingPack(profileId: String = state.value.profileId) {
        change { s ->
            s.copy(
                profiles =
                    s.profiles.map { profile ->
                        if (profile.id == profileId)
                            profile.copy(
                                pack =
                                    profile.pack?.copy(
                                        followAddress = null,
                                        nextVersion = null,
                                        mods = emptyList(),
                                        memberVersions = emptyMap(),
                                    )
                            )
                        else profile
                    }
            )
        }
        saveSettings()
        toast("Stopped following this pack. You can now update and change its mods yourself.")
    }

    fun checkPackUpdates() {
        state.value.profiles.forEach { profile -> background { checkPackUpdate(profile) } }
    }

    /** Reads the newer version of the pack that [profile] follows, if there is one. */
    private suspend fun checkPackUpdate(profile: Profile) {
        val source = io.packSource ?: return
        val info = profile.pack
        if (info?.followAddress == null) return
        val next = source.following(info)
        change { s ->
            s.copy(
                profiles =
                    s.profiles.map { p ->
                        if (p.id == profile.id && p.pack?.followAddress == info.followAddress)
                            p.copy(pack = p.pack.copy(nextVersion = next?.version))
                        else p
                    }
            )
        }
    }

    /** Checks every followed pack and waits for all of them. A pack that cannot be read is logged. */
    private suspend fun checkAllPackUpdates() = coroutineScope {
        state.value.profiles
            .map { profile ->
                async {
                    try {
                        checkPackUpdate(profile)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        io.logger.error("pack update", e)
                    }
                }
            }
            .awaitAll()
    }

    /** Updates the profile [profileId] to [pack]. It does not need to be the profile in use. */
    fun updatePack(pack: Pack, profileId: String = state.value.profileId) {
        if (state.value.trouble != null) stopBrokenModTest()
        if (state.value.connection.kind == ConnectionKind.OFFLINE) {
            toast("Needs a connection")
            return
        }
        val p = state.value.profiles.find { it.id == profileId } ?: return
        val info = p.pack ?: return
        var managed = info.mods
        val items = packUpdateItems(state.value, pack, p.id)
        items.forEach { i ->
            if (
                state.value.installed[i.id]?.source == ModSource.LOCAL ||
                    state.value.catalog.find { it.id == i.id }?.localFile != null ||
                    i.kind == PackKind.LOCAL
            )
                return@forEach
            when (i.kind) {
                PackKind.ADD -> {
                    if (i.id in state.value.installed) setOn(listOf(i.id), true, p.id)
                    else
                        queue(
                            i.id,
                            DownloadKind.INSTALL,
                            p.id,
                            version = i.nextVersion ?: i.version,
                            quiet = true,
                        )
                    if (i.id !in managed) managed = managed + i.id
                }
                PackKind.REM -> {
                    setOn(listOf(i.id), false, p.id)
                    managed = managed - i.id
                }
                PackKind.CHG ->
                    queue(i.id, DownloadKind.UPDATE, p.id, version = i.nextVersion, quiet = true)
                else -> Unit
            }
        }
        val v = info.nextVersion ?: pack.version
        change {
            it.copy(
                profiles =
                    it.profiles.map { q ->
                        if (q.id == p.id)
                            q.copy(
                                pack =
                                    info.copy(
                                        version = v,
                                        nextVersion = null,
                                        mods = managed,
                                        memberVersions =
                                            managed.associateWith { id ->
                                                items
                                                    .firstOrNull { it.id == id }
                                                    ?.let {
                                                        if (it.kind == PackKind.NEWER)
                                                            it.version.orEmpty()
                                                        else
                                                            (it.nextVersion ?: it.version).orEmpty()
                                                    }
                                                    ?: info.memberVersions[id]
                                                    ?: verOf(state.value, id, p.id).orEmpty()
                                            },
                                    )
                            )
                        else q
                    }
            )
        }
        toast("${shortName(p.name)} is now $v")
    }

    /** The pack of the mods that are on in [profileId], which does not need to be the profile in use. */
    fun shareProfile(
        name: String = state.value.profile().name,
        version: String = "1.0",
        by: String = "",
        includeLocal: Boolean = false,
        includeSettings: Boolean = false,
        followAddress: String? = null,
        profileId: String = state.value.profileId,
    ): Pack {
        val s = state.value
        return Pack(
            name,
            by,
            version,
            s.installed.keys
                .filter {
                    isOn(s, it, profileId) &&
                        (includeLocal || s.installed[it]?.source != ModSource.LOCAL)
                }
                .map {
                    PackItem(
                        if (s.installed[it]?.source == ModSource.LOCAL) PackKind.LOCAL
                        else PackKind.VER,
                        it,
                        verOf(s, it, profileId),
                    )
                },
            followAddress = followAddress,
            includeSettings = includeSettings,
        )
    }

    /** Keeps what the player entered for [pack], so that the next share of the profile starts with it. */
    fun rememberShare(profileId: String, pack: Pack) {
        change { s ->
            s.copy(
                profiles =
                    s.profiles.map {
                        if (it.id == profileId)
                            it.copy(lastShare = ShareInfo(pack.name, pack.version, pack.by, pack.followAddress))
                        else it
                    }
            )
        }
    }

    /** Adopt explicitly selected pack payloads already materialized by pack IO. They remain off. */
    fun addPreparedLocalMods(mods: List<Pair<CatalogMod, InstalledMod>>) {
        require(mods.all { it.second.source == ModSource.LOCAL && it.first.id == it.second.id })
        change { s ->
            s.copy(
                catalog =
                    s.catalog.filterNot { m -> mods.any { it.first.id == m.id } } +
                        mods.map { it.first },
                installed =
                    s.installed +
                        mods
                            .filter { it.first.id !in s.installed }
                            .associate { (mod, m) ->
                                mod.id to
                                    m.copy(
                                        profiles =
                                            s.profiles.associate {
                                                it.id to ProfileMod(false, m.defaultVersion)
                                            }
                                    )
                            },
            )
        }
        applyAndSave()
    }

    private fun localChange(path: String, replaceId: String? = null, block: suspend () -> Unit) {
        val request = LocalFileChange(java.io.File(path).absoluteFile.normalize(), replaceId)
        val requested = System.nanoTime()
        synchronized(lock) {
            val s = state.value
            if (closing.get()) return
            if (replaceId != null && s.installed[replaceId]?.source != ModSource.LOCAL) return
            if (request in s.localChanges || (replaceId != null && s.replacing(replaceId))) {
                toast("Already processing this mod. Wait for it to finish before trying again.")
                return
            }
            change { it.copy(localChanges = it.localChanges + request) }
            disk {
                val started = System.nanoTime()
                try {
                    block()
                } finally {
                    change { it.copy(localChanges = it.localChanges - request) }
                    val finished = System.nanoTime()
                    if (finished - requested >= 2_000_000_000L) {
                        val action = if (replaceId == null) "add" else "replace"
                        val queued = (started - requested) / 1_000_000
                        val processed = (finished - started) / 1_000_000
                        io.logger.slow("Local $action: queued $queued ms, processed $processed ms")
                    }
                }
            }
        }
    }

    /**
     * Store a new payload under the existing identity and a separate version so Undo never
     * overwrites the previous file. Profile on/off switches remain unchanged.
     */
    fun replaceLocal(id: String, path: String) {
        localChange(path, id) {
            val previous = state.value.installed[id] ?: return@localChange
            val oldMod = state.value.mod(id)
            val version = "local-" + java.util.UUID.randomUUID().toString()
            io.modStore.put(id, version, DownloadedFile(path, PayloadOrigin.LOCAL_FILE))
            val filename = java.io.File(path).name
            change { s ->
                val current = s.installed[id] ?: return@change s
                s.copy(
                    catalog =
                        s.catalog.map { mod ->
                            if (mod.id == id)
                                mod.copy(
                                    localFile = filename,
                                    versions = mod.versions + ModVersion(version),
                                )
                            else mod
                        },
                    installed =
                        s.installed +
                            (id to
                                current.copy(
                                    fileName = filename,
                                    versions = current.versions + version,
                                    defaultVersion = version,
                                    profiles =
                                        current.profiles.mapValues { (_, pm) ->
                                            pm.copy(version = version)
                                        },
                                    fileMissing = false,
                                )),
                )
            }
            // Uninstall can remove the target while put is copying its files.
            if (state.value.installed[id]?.defaultVersion != version) return@localChange
            io.modStore.protect(setOf(id))
            toast(
                "Replaced ${oldMod.name} in your Library",
                "Undo",
                ms = 8000,
                undo = {
                    change { s ->
                        val current = s.installed[id] ?: return@change s
                        s.copy(
                            catalog = s.catalog.map { if (it.id == id) oldMod else it },
                            installed =
                                s.installed +
                                    (id to
                                        previous.copy(
                                            profiles =
                                                current.profiles.mapValues { (profile, pm) ->
                                                    pm.copy(
                                                        version =
                                                            previous.profiles[profile]?.version
                                                                ?: previous.defaultVersion
                                                    )
                                                }
                                        )),
                        )
                    }
                    applyAndSave()
                },
            )
            applyAndSave()
        }
    }

    fun addLocal(path: String) {
        val p = state.value.profileId
        localChange(path) {
            val (mod, installed) = io.modStore.addLocal(path)
            if (mod.id in state.value.installed) {
                toast("${mod.name} is already in your Library")
                return@localChange
            }
            change {
                it.copy(
                    catalog = it.catalog.filterNot { m -> m.id == mod.id } + mod,
                    installed =
                        it.installed +
                            (mod.id to
                                installed.copy(
                                    profiles =
                                        installed.profiles +
                                            (p to ProfileMod(true, installed.defaultVersion))
                                )),
                )
            }
            toast(
                "Added ${shortName(installed.fileName ?: mod.name)} to your Library and turned it on",
                "Undo",
                undo = { uninstallSilently(listOf(mod.id)) },
            )
            applyAndSave(allowLoader = true)
        }
    }

    fun retryApply() = applyAndSave(force = true)

    fun takeOverExistingMods(folder: String) {
        background { adoptExistingMods(folder, false) }
    }

    /**
     * The game folder chosen in Settings. Like at first start, a folder without NuclearOption.exe
     * or NuclearOption.x86_64 is refused, and NNOMM offers to take over the mods that are already
     * in the folder.
     */
    fun chooseGameFolder(folder: String) {
        background {
            if (!diskAwait { nnomm.core.io.real.hasGameExecutable(java.nio.file.Path.of(folder)) }) {
                toast(
                    "This folder has no NuclearOption.exe or NuclearOption.x86_64. Choose the folder of Nuclear Option."
                )
                return@background
            }
            setSetting("gamePath", JsonPrimitive(folder))
            val found = io.gameFolder.modsToTakeOver(folder)
            if (found > 0)
                toast(
                    "${plural(found, "mod is", "mods are")} already in this game folder. " +
                        "Take ${if (found == 1) "it" else "them"} over to see ${if (found == 1) "it" else "them"} in your Library.",
                    "Take over",
                    ms = 30000,
                    undo = { takeOverExistingMods(folder) },
                )
        }
    }

    /** Await adoption before dismissing first start; failure leaves confirmation available. */
    suspend fun confirmFirstStart(folder: String) = adoptExistingMods(folder, true)

    private suspend fun adoptExistingMods(folder: String, complete: Boolean) {
        val game = io.gameFolder.inspect(folder)
        val existing = diskAwait { io.gameFolder.takeOver(folder) }
        change { s ->
            val catalog = (s.catalog + existing.map { it.first }).distinctBy { it.id }
            val installed =
                s.installed +
                    existing.associate { (mod, m) ->
                        val previous = s.installed[mod.id]
                        mod.id to
                            (previous?.copy(
                                versions = previous.versions + m.versions,
                                profiles = m.profiles + previous.profiles,
                            ) ?: m)
                    }
            val on = installed.values.count { it.profiles["default"]?.on == true }
            s.copy(
                game = game,
                settings =
                    s.settings.copy(
                        general = s.settings.general + ("gamePath" to JsonPrimitive(folder))
                    ),
                catalog = catalog,
                installed = installed,
                firstStart = FirstStart(complete || s.firstStart.complete, on, installed.size - on),
            )
        }
        disk {} // Count the adopted versions after they are in the Library.
    }

    /** Notices share the store's toast lifetime and are cancelled with the store. */
    fun forwardNotices(notices: kotlinx.coroutines.channels.ReceiveChannel<String>) {
        worker.launch {
            for (message in notices) {
                if (
                    message.contains("takeover", true) ||
                        message.contains("Take over", true) ||
                        message.contains("Ownership is missing")
                )
                    toast(
                        message,
                        "Take over",
                        ms = 30000,
                        undo = { state.value.game.folder?.let(::takeOverExistingMods) },
                    )
                else toast(message)
            }
        }
    }

    fun completeFirstStart() {
        change { it.copy(firstStart = it.firstStart.copy(complete = true)) }
    }

    private fun installMissingLoader() {
        val folder = state.value.game.folder ?: return
        disk {
            try {
                val before = io.gameFolder.inspect(folder)
                installBlock(before)?.let { throw it }
                io.gameFolder.installLoader(folder)
                val game = io.gameFolder.inspect(folder)
                change { it.copy(game = game) }
                if (game.loaderPresent && game.loaderVersion == "5.4.23.4" && game.loaderComplete)
                    announceLoaderInstalled(game)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                io.logger.error("install loader", e)
                toast(
                    "Could not install the mod loader. ${loaderFailureHelp(e)}",
                    "Retry",
                    ms = 30000,
                    undo = { installMissingLoader() },
                )
            }
        }
    }

    fun repairLoader() {
        val folder = state.value.game.folder ?: return
        disk {
            try {
                io.gameFolder.repairLoader(folder)
                val game = io.gameFolder.inspect(folder)
                change { it.copy(game = game) }
                toast("Mod loader Repair finished.")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                io.logger.error("repair loader", e)
                toast(
                    "Could not repair the mod loader. ${loaderFailureHelp(e)}",
                    when (e) {
                        is LoaderNotInstalled -> "Install"
                        is LoaderRepairRefused -> null
                        else -> "Retry"
                    },
                    ms = 30000,
                    undo =
                        when (e) {
                            is LoaderNotInstalled -> {
                                { installMissingLoader() }
                            }
                            is LoaderRepairRefused -> null
                            else -> {
                                { repairLoader() }
                            }
                        },
                )
            }
        }
    }

    private val visibleMetadataIds = mutableMapOf<String, Int>()

    fun metadataVisible(id: String): () -> Unit {
        synchronized(visibleMetadataIds) {
            visibleMetadataIds[id] = (visibleMetadataIds[id] ?: 0) + 1
        }
        loadMetadata(setOf(id), visibleOnly = true)
        return {
            synchronized(visibleMetadataIds) {
                val count = (visibleMetadataIds[id] ?: 1) - 1
                if (count == 0) visibleMetadataIds.remove(id) else visibleMetadataIds[id] = count
            }
        }
    }

    private fun requestMetadata(key: String): Boolean =
        synchronized(metadataRequested) {
            if ((metadataRequested[key] ?: 0) > io.clock.nowMillis()) false
            else {
                metadataRequested[key] = io.clock.nowMillis() + 300_000
                true
            }
        }

    fun loadMetadata(
        ids: Set<String> = state.value.catalog.map { it.id }.toSet(),
        backgroundLoad: Boolean = false,
        visibleOnly: Boolean = false,
    ) {
        val snapshot = state.value
        snapshot.catalog
            .filter { it.id in ids }
            .forEach { mod ->
                listOfNotNull(mod.newestRelease, mod.newerPreRelease, mod.oldestVersion)
                    .distinctBy { it.version }
                    .forEach { version ->
                        if (version.downloadUrl != null)
                            background {
                                (if (backgroundLoad) backgroundMetadataSlots else metadataSlots)
                                    .withPermit {
                                        if (
                                            visibleOnly &&
                                                synchronized(visibleMetadataIds) {
                                                    mod.id !in visibleMetadataIds
                                                }
                                        )
                                            return@withPermit
                                        if (!requestMetadata("${mod.id}/${version.version}"))
                                            return@withPermit
                                        val key = "${mod.id}/${version.version}"
                                        change {
                                            it.copy(
                                                metadataStatus =
                                                    it.metadataStatus + (key to LoadStatus.LOADING)
                                            )
                                        }
                                        val meta =
                                            try {
                                                io.meta.metadata(mod, version)
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                io.logger.error("metadata", e)
                                                change {
                                                    it.copy(
                                                        metadataStatus =
                                                            it.metadataStatus +
                                                                (key to LoadStatus.FAILED)
                                                    )
                                                }
                                                return@withPermit
                                            }
                                        if (meta.sizeKb != null || meta.dateMillis != null)
                                            metadataRequested[key] = Long.MAX_VALUE
                                        change {
                                            it.copy(
                                                metadataStatus =
                                                    it.metadataStatus + (key to LoadStatus.READY)
                                            )
                                        }
                                        change { s ->
                                            s.copy(
                                                catalog =
                                                    s.catalog.map { m ->
                                                        if (m.id != mod.id) m
                                                        else
                                                            m.copy(
                                                                versions =
                                                                    m.versions.map { v ->
                                                                        if (
                                                                            v.version !=
                                                                                version.version
                                                                        )
                                                                            v
                                                                        else
                                                                            v.copy(
                                                                                sizeKb =
                                                                                    meta.sizeKb,
                                                                                dateMillis =
                                                                                    meta.dateMillis,
                                                                            )
                                                                    }
                                                            )
                                                    }
                                            )
                                        }
                                    }
                            }
                    }
            }
    }

    private var refreshSchedule: Job? = null

    fun startRegistrySchedule() {
        refreshSchedule?.cancel()
        refreshSchedule =
            worker.launch {
                state
                    .map { it.settings.general["checkUpdates"]?.content }
                    .distinctUntilChanged()
                    .collectLatest { choice ->
                        if (choice != "Only when I ask") refreshRegistry()
                        if (choice == "Every hour while NNOMM is open")
                            while (isActive) {
                                delay(3600000)
                                refreshRegistry()
                            }
                    }
            }
    }

    fun findGameFolder() {
        background {
            val folder = io.gameFolder.find(state.value.settings)
            if (folder == null) toast("Nuclear Option was not found. Choose its folder.")
            else setSetting("gamePath", JsonPrimitive(folder))
        }
    }

    fun resetSettings() {
        change {
            it.copy(
                settings =
                    defaultSettings()
                        .copy(
                            general =
                                defaultSettings().general +
                                    mapOf(
                                        "gamePath" to JsonPrimitive(it.game.folder.orEmpty()),
                                        "store" to
                                            (it.settings.general["store"] ?: JsonPrimitive("")),
                                    )
                        )
            )
        }
        saveSettings()
    }

    /**
     * Call only after the UI danger-zone confirmation. Payloads and game files remain recoverable.
     */
    fun removeEverything() {
        if (state.value.gameRunning) {
            toast("Close Nuclear Option before removing mods.")
            return
        }
        state.value.installed.keys.forEach(::cancelDownload)
        disk {
            if (io.launcher.running.value || state.value.gameRunning) {
                toast("Close Nuclear Option before removing mods.")
                return@disk
            }
            val snapshot = state.value
            // Every mod leaves the Library, as with Uninstall. Stored copies stay on disk (logical removal).
            val keep = emptyMap<String, InstalledMod>()
            val remove = snapshot.installed.keys
            io.modStore.protect(snapshot.installed.keys)
            val proposed = snapshot.copy(installed = keep)
            try {
                if (snapshot.game.folder != null) {
                    check(!snapshot.game.folderMissing) {
                        "The game folder was not found. Choose it in Settings and Retry."
                    }
                    prepareGameFolder(proposed, modAction = false)
                    check(!io.launcher.running.value && !state.value.gameRunning) {
                        "Close Nuclear Option before removing mods."
                    }
                    check(io.gameFolder.applySucceeded) {
                        "The game folder needs attention. Retry or take over existing mods."
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason =
                    if (io.launcher.running.value || state.value.gameRunning)
                        "Close Nuclear Option before removing mods."
                    else
                        io.gameFolder.applyProblems
                            ?.value
                            .orEmpty()
                            .values
                            .distinct()
                            .joinToString(" ")
                            .ifBlank {
                                if (snapshot.game.folderMissing)
                                    "The game folder was not found. Choose it in Settings and Retry."
                                else
                                    "The game folder needs attention. Retry or take over existing mods."
                            }
                toast(
                    "Could not remove all mods. $reason",
                    "Retry",
                    ms = 30000,
                    undo = { removeEverything() },
                )
                if (reason.contains("take over", true))
                    toast(
                        "Take over existing mods to let NNOMM manage them.",
                        "Take over",
                        ms = 30000,
                        undo = { state.value.game.folder?.let(::takeOverExistingMods) },
                    )
                return@disk
            }
            // Publish the completed mod removal before the independent loader operation.
            change { it.copy(installed = keep, deferredModChange = false) }
            try {
                io.persistence?.save(state.value)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                io.logger.error("save removal", e)
                toast(
                    if (snapshot.game.folder == null)
                        "The Library changed, but it could not be saved. Try saving again before closing NNOMM."
                    else
                        "Mods were removed from the game, but the Library could not be saved. Try saving again before closing NNOMM.",
                    "Retry",
                    ms = 30000,
                    undo = {
                        background {
                            flush()
                            toast("Saved the Library.")
                        }
                    },
                )
            }
            io.modStore.remove(remove.toList())
            val result =
                buildList {
                        if (remove.isNotEmpty())
                            add("Removed ${plural(remove.size, "mod", "mods")} from the Library and every profile.")
                        if (snapshot.installed.isEmpty()) add("There are no mods to remove.")
                        if (snapshot.game.folder == null)
                            add(
                                "No game folder is selected. If mods remain in a game folder, choose that folder and press Play to remove them."
                            )
                    }
                    .joinToString(" ")
            toast(result)
            snapshot.game.folder?.let { removeLoaderAfterMods(it) }
        }
    }

    private suspend fun removeLoaderAfterMods(folder: String) {
        try {
            check(!io.launcher.running.value && !state.value.gameRunning)
            val beforePlatform = io.gameFolder.inspect(folder).platform
            val result = io.gameFolder.removeLoader(folder)
            val game = io.gameFolder.inspect(folder)
            change { it.copy(game = game) }
            if (result.removed > 0)
                toast(
                    "NNOMM-installed mod loader files were removed." +
                        (if (result.kept) " Existing loader files were kept." else "") +
                        if (beforePlatform == GamePlatform.LINUX_NATIVE)
                            " Remove ./run_bepinex.sh %command% from this game's Steam launch options so Steam can start the game."
                        else ""
                )
            else if (result.kept)
                toast("Existing mod loader files were kept. NNOMM did not install them.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            io.logger.error("remove loader", e)
            toast(
                "Mod removal is complete. Could not remove the mod loader. ${loaderFailureHelp(e)}",
                "Retry",
                ms = 30000,
                undo = {
                    disk {
                        state.value.game.folder?.let { removeLoaderAfterMods(it) }
                            ?: toast("Choose the game folder in Settings first.")
                    }
                },
            )
        }
    }

    fun clearUnusedFiles() {
        disk {
            io.modStore.clearUnused { state.value }
            refreshStoreUsage()
        }
    }

    private suspend fun updateStoreUsage(includeClearEstimate: Boolean) {
        val snapshot = state.value
        val bytes = io.modStore.usedBytes()
        val installedByMod = io.modStore.installedBytesByMod(snapshot)
        val installed = installedByMod?.values?.sum() ?: io.modStore.installedBytes(snapshot)
        val unused =
            if (includeClearEstimate) (io.modStore.unusedBytes(snapshot) + 1023) / 1024
            else snapshot.storeUnusedKb ?: snapshot.storeUnusedMb?.times(1024)
        change {
            it.copy(
                storeUsedMb = bytes / 1024 / 1024,
                storeUsedBytes = bytes,
                storeUsedKb = (installed + 1023) / 1024,
                installedBytesByMod = installedByMod,
                storeUnusedMb = unused?.div(1024),
                storeUnusedKb = unused,
            )
        }
    }

    fun refreshStoreUsage() {
        synchronized(lock) {
            if (state.value.storeScanStatus == LoadStatus.LOADING) return
            change { it.copy(storeScanStatus = LoadStatus.LOADING) }
        }
        disk {} // LOADING survives an interrupted scan until the estimate finishes.
    }

    fun moveStore(folder: String) {
        disk {
            io.modStore.moveTo(folder)
            change {
                it.copy(
                    settings =
                        it.settings.copy(
                            general = it.settings.general + ("store" to JsonPrimitive(folder))
                        )
                )
            }
            refreshStoreUsage()
        }
    }

    fun loadReleaseNotes(id: String) {
        synchronized(lock) {
            if (state.value.notesStatus[id] in setOf(LoadStatus.LOADING, LoadStatus.READY)) return
            change { it.copy(notesStatus = it.notesStatus + (id to LoadStatus.LOADING)) }
        }
        background {
            try {
                val notes = io.releaseNotes.releases(state.value.mod(id))
                change {
                    it.copy(
                        releaseNotes = it.releaseNotes + (id to notes),
                        notesStatus = it.notesStatus + (id to LoadStatus.READY),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                io.logger.error("release notes", e)
                change { it.copy(notesStatus = it.notesStatus + (id to LoadStatus.FAILED)) }
            }
        }
    }

    private val readmeLoads = MutableStateFlow<Map<String, ReadmeLoad>>(emptyMap())

    /** Readmes by mod id. Kept apart from [state], so that a readme never redraws the lists. */
    val readmes: StateFlow<Map<String, ReadmeLoad>> = readmeLoads.asStateFlow()

    /** Loads a mod's readme once; after a failure, the next call tries again. */
    fun loadReadme(id: String) {
        synchronized(lock) {
            val status = readmeLoads.value[id]?.status
            if (status == LoadStatus.LOADING || status == LoadStatus.READY) return
            readmeLoads.value += id to ReadmeLoad(LoadStatus.LOADING)
        }
        background {
            val load =
                try {
                    ReadmeLoad(LoadStatus.READY, io.readme.readme(state.value.mod(id)))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    io.logger.error("readme", e)
                    ReadmeLoad(LoadStatus.FAILED)
                }
            synchronized(lock) { readmeLoads.value += id to load }
        }
    }

    /** The bytes of one picture of a readme; runs on the IO threads. */
    suspend fun readmeImage(url: String): ByteArray = io.readme.image(url)

    private fun sameFailedRow(a: Download, b: Download) =
        a.error != null && a.id == b.id && a.profile == b.profile && a.version == b.version

    /** Starts one failed download again: this row, not another download of the same mod. */
    fun retryDownload(failed: Download) {
        val current = state.value.downloads
        val row = current.firstOrNull { sameFailedRow(it, failed) } ?: return
        val parent =
            current.firstOrNull {
                it.error != null &&
                    it.atomic &&
                    it.id != row.id &&
                    it.profile == row.profile &&
                    row.id in it.withDependencies &&
                    it.kind in setOf(DownloadKind.INSTALL, DownloadKind.UPDATE)
            }
        if (parent != null) {
            removeFailedDownload(row)
            queueAtomic(
                parent.id,
                parent.kind,
                parent.profile,
                parent.version,
                parent.quiet,
                parent.pinned,
            )
            return
        }
        if (row.atomic && row.kind in setOf(DownloadKind.INSTALL, DownloadKind.UPDATE)) {
            queueAtomic(row.id, row.kind, row.profile, row.version, row.quiet, row.pinned)
        } else {
            queue(row.id, row.kind, row.profile, row.version, row.quiet)
        }
    }

    /** Takes one failed download out of the list. Other downloads of the same mod go on. */
    fun removeFailedDownload(failed: Download) {
        change { it.copy(downloads = it.downloads.filterNot { d -> sameFailedRow(d, failed) }) }
    }

    fun refreshRegistry(announce: Boolean = false) {
        change { it.copy(connection = CatalogConnection(ConnectionKind.LOADING)) }
        background {
            val snapshot =
                try {
                    io.registry.readSnapshot()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    io.logger.error("registry", e)
                    val saved =
                        try {
                            io.registry.saved()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            io.logger.error("registry cache", e)
                            null
                        }
                    change {
                        it.copy(
                            catalog = mergeCatalog(saved?.first.orEmpty(), it),
                            connection =
                                CatalogConnection(
                                    ConnectionKind.OFFLINE,
                                    saved?.second ?: it.connection.readAtMillis,
                                ),
                        )
                    }
                    return@background
                }
            val mods = cleanCatalogTags(snapshot.mods)
            if (snapshot.savedAtMillis != null) {
                change {
                    it.copy(
                        catalog = mergeCatalog(mods, it),
                        connection =
                            CatalogConnection(ConnectionKind.OFFLINE, snapshot.savedAtMillis),
                    )
                }
                return@background
            }
            val now = io.clock.nowMillis()
            change {
                it.copy(
                    catalog = mergeCatalog(mods, it),
                    connection = CatalogConnection(ConnectionKind.READY, now),
                    nowMillis = now,
                )
            }
            if (announce) {
                // Look for updates also reads the followed modpacks, and waits for them to say
                // what has an update.
                checkAllPackUpdates()
                val s = state.value
                val mods = updates(s).size
                val packs = s.profiles.filter { it.pack?.nextVersion != null }
                toast(
                    (if (mods == 0) "All mods are up to date"
                    else plural(mods, "mod has an update", "mods have an update")) +
                        when (packs.size) {
                            0 -> ""
                            1 -> ". ${packs[0].name} has a modpack update"
                            else -> ". ${packs.size} profiles have a modpack update"
                        },
                    if (mods > 0) "Show" else null,
                    if (mods > 0) UiAction(ActionKind.LIBRARYFILTER, "upd") else null,
                )
            } else checkPackUpdates()
            if (state.value.setting("onUpdate")?.content == "Update by itself") updateAll()
            try {
                io.registry.save(mods, now)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                io.logger.error("registry save", e)
                toast("Could not save the mod list. The current list is ready to use.")
            }
        }
    }

    private fun mergeCatalog(mods: List<CatalogMod>, s: AppState): List<CatalogMod> {
        val previous = s.catalog.associateBy { it.id }
        val enriched =
            mods.map { mod ->
                val versions = previous[mod.id]?.versions.orEmpty().associateBy { it.version }
                mod.copy(
                    versions =
                        mod.versions.map { version ->
                            val old =
                                versions[version.version]?.takeIf {
                                    it.downloadUrl == version.downloadUrl
                                }
                            version.copy(
                                sizeKb = version.sizeKb ?: old?.sizeKb,
                                dateMillis = version.dateMillis ?: old?.dateMillis,
                            )
                        }
                )
            }
        return (enriched + s.catalog.filter { it.id in s.installed || it.localFile != null })
            .distinctBy { it.id }
            .let(::cleanCatalogTags)
    }

    private suspend fun drainAndClose() {
        try {
            persistenceJob?.cancel()
            launcherObserver.cancel()
            refreshSchedule?.cancel()
            diskQueue.close()
            diskWorker.join()
            flush()
            closed.complete(Unit)
        } catch (e: Exception) {
            closed.completeExceptionally(e)
            io.logger.error("shutdown", e)
        } finally {
            worker.cancel()
        }
    }

    suspend fun shutdown() {
        if (closing.compareAndSet(false, true)) drainAndClose()
        closed.await()
    }

    override fun close() {
        if (closing.compareAndSet(false, true)) worker.launch { drainAndClose() }
    }
}
