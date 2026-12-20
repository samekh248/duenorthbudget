package app.duenorth.budget

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.duenorth.budget.core.BankSyncTransport
import app.duenorth.budget.core.BudgetConflict
import app.duenorth.budget.core.BudgetLibrary
import app.duenorth.budget.core.BudgetSummary
import app.duenorth.budget.core.ForcedWrite
import app.duenorth.budget.core.FormatPrefs
import app.duenorth.budget.core.HttpBankSyncTransport
import app.duenorth.budget.core.LedgerFilter
import app.duenorth.budget.core.MonthFillKind
import app.duenorth.budget.core.MonthReviewPage
import app.duenorth.budget.core.MonthShell
import app.duenorth.budget.core.NetWorthPage
import app.duenorth.budget.core.OnboardingProgress
import app.duenorth.budget.core.PhoneSettings
import app.duenorth.budget.core.RefreshGate
import app.duenorth.budget.core.RegisterPage
import app.duenorth.budget.core.SampleBudgets
import app.duenorth.budget.core.ScheduleDetails
import app.duenorth.budget.core.ScheduleSummary
import app.duenorth.budget.core.ServerProbe
import app.duenorth.budget.core.SyncCoordinator
import app.duenorth.budget.core.WriteResult
import app.duenorth.budget.core.activeInstance
import app.duenorth.budget.design.MonthWindow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.YearMonth

class ShellViewModel(
    internal val library: BudgetLibrary,
    internal val sync: SyncCoordinator,
    internal val bankSyncTransport: BankSyncTransport = HttpBankSyncTransport(),
    internal val developerMode: Boolean = false,
    internal val probe: ServerProbe = ServerProbe(),
    /** Reschedules the background job when its interval changes in settings. */
    internal val onBackgroundSyncHours: (Int) -> Unit = {},
    /** Where file and network work runs. Tests pass the main thread, so idling its looper runs that work to the end. */
    internal val io: CoroutineDispatcher = Dispatchers.IO,
    /** The sample budgets of this build: [buildSamples], which is null in release builds. */
    sampleSource: SampleBudgets? = buildSamples,
) : ViewModel() {
    /** The samples developer mode offers; none outside it, or in a build without them. */
    internal val samples: SampleBudgets? = sampleSource?.takeIf { developerMode }
    internal val shellGate = RefreshGate<MonthShell>()
    private val registerGate = RefreshGate<RegisterPage>()
    internal val months = OpenMonthStore()

    /** The budget whose months [months] holds, so a reload of the same budget stays on the month showing. */
    private var monthsBudgetId: String? = null
    internal val history = ArrayDeque<ShellRoute>()

    /** Category note saves, written in the order they were made. */

    private val _state =
        MutableStateFlow(
            ShellUiState(
                developerMode = developerMode,
                sampleBudgets = samples?.all.orEmpty(),
                defaultBudgetName = samples?.walkthroughName.orEmpty(),
            ),
        )
    val state: StateFlow<ShellUiState> = _state.asStateFlow()

    /** For the view model's extension files, such as `ShellViewModelMonth.kt`. */
    internal fun mutate(transform: (ShellUiState) -> ShellUiState) = _state.update(transform)

    internal var writing = false

    /** What the feature holders reach the rest of the shell through. */
    private val host: ShellHost =
        object : ShellHost {
            override val state get() = this@ShellViewModel.state
            override val scope get() = viewModelScope
            override val library get() = this@ShellViewModel.library
            override val sync get() = this@ShellViewModel.sync
            override val bankSyncTransport get() = this@ShellViewModel.bankSyncTransport
            override val probe get() = this@ShellViewModel.probe
            override val io get() = this@ShellViewModel.io
            override val orderedIo = this@ShellViewModel.io.limitedParallelism(1)
            override val writing get() = this@ShellViewModel.writing

            override fun mutate(transform: (ShellUiState) -> ShellUiState) = this@ShellViewModel.mutate(transform)

            override fun push(route: ShellRoute) = this@ShellViewModel.push(route)

            override fun back() {
                this@ShellViewModel.back()
            }

            override fun launchWrite(block: suspend (String) -> Unit) = this@ShellViewModel.launchWrite(block)

            override suspend fun publish(
                result: WriteResult,
                accountId: String,
                stayOnRegister: Boolean,
            ) = this@ShellViewModel.publish(result, accountId, stayOnRegister)

            override suspend fun reload() = this@ShellViewModel.reload()

            override fun loadPayees() = payees.load()

            override fun clearHistory() = history.clear()

            override fun replaceHistory(routes: List<ShellRoute>) {
                history.clear()
                history.addAll(routes)
            }

            override fun dropLastHistory() {
                history.removeLastOrNull()
            }

            override fun openAddAccount() = accounts.openAdd()

            override fun finishOnboarding() = onboarding.finish()

            override suspend fun startGetStarted(budgetId: String) = getStarted.start(budgetId)

            override fun startBudgetEdit() = budgetEdit.start()

            override fun openNewSchedule() = schedules.openNew()

            override fun refresh() = this@ShellViewModel.refresh()

            override fun forgetMonths() = months.invalidate()

            override fun openFromSettings(
                route: ShellRoute,
                page: SettingsPage,
            ) = settingsUi.openFrom(route, page)

            override fun returnToSettings(page: SettingsPage?) = settingsUi.returnTo(page)

            override fun cancelBudgetEdit() = budgetEdit.cancel()

            override fun fillBudgetEdit(kind: MonthFillKind) = budgetEdit.fill(kind)

            override fun createBudget(
                name: String,
                currency: String,
            ) = budgetFiles.createBudget(name, currency)

            override fun onBackgroundSyncHours(hours: Int) = this@ShellViewModel.onBackgroundSyncHours(hours)

            override fun setNetWorthIncludeOffBudget(include: Boolean) = this@ShellViewModel.setNetWorthIncludeOffBudget(include)

            override fun editorMonth() = this@ShellViewModel.editorMonth()

            override val shellGate get() = this@ShellViewModel.shellGate

            override fun loadCategoryNote(categoryId: String) = templates.loadNote(categoryId)

            override fun applyTemplatesInBudgetEdit(overwrite: Boolean) = budgetEdit.applyTemplates(overwrite)

            override suspend fun afterMonthWrite(budgetId: String) = this@ShellViewModel.afterMonthWrite(budgetId)

            override fun replaceRoute(route: ShellRoute) = this@ShellViewModel.replaceRoute(route)

            override fun moveInBudgetEdit(
                fromCategoryId: String,
                toCategoryId: String,
                amountText: String,
            ) = budgetEdit.move(fromCategoryId, toCategoryId, amountText)

            override fun transferToBudget(
                categoryId: String,
                amountText: String,
            ) = month.transferToBudget(categoryId, amountText)

            override fun signOut(preferSettings: Boolean) = budgetFiles.signOut(preferSettings)

            override fun refreshOnboardingFiles() = onboarding.refreshFiles()

            override fun finishBrowserSignIn(
                saved: OnboardingProgress,
                error: String?,
            ) = onboarding.finishBrowserSignIn(saved, error)

            override suspend fun reloadAccount(accountId: String) = apply(load(accountId), accountId)
        }

    /** The inbox: filing, deleting and opening what came in. */
    val inbox: InboxHolder = InboxHolder(host)

    /** Bank sync: every SimpleFIN account fetches, then the budget syncs. */
    val bankSync: BankSyncHolder = BankSyncHolder(host)

    /** Payees: the payees page, renaming and merging, and the names payee boxes offer. */
    val payees: PayeesHolder = PayeesHolder(host)

    /** Importing: a file preview, a bank fetch and the review of what came in. */
    val import: ImportHolder = ImportHolder(host)

    /** Servers: the instances list, OpenID sign-in, switching and removing a server, and server checks. */
    val servers: ServersHolder = ServersHolder(host)

    /** Settings: its pages, formats, appearance, experimental features, export, encryption and repairs. */
    val settingsUi: SettingsHolder = SettingsHolder(host, payees, servers)

    /** Envelopes: budgeting into categories, moving and holding money, and managing groups and categories. */
    val envelopes: EnvelopesHolder = EnvelopesHolder(host)

    /** The register: an account's transactions, the transaction form, select mode, search and matching. */
    val register: RegisterHolder = RegisterHolder(host, inbox)

    /** Reconcile: matching an account's cleared transactions to a statement. */
    val reconcile: ReconcileHolder = ReconcileHolder(host, register)

    /** Budget files: creating, opening, switching and replacing a budget, unlocking it, signing out and syncing it. */
    val budgetFiles: BudgetFilesHolder = BudgetFilesHolder(host, samples, developerMode, settingsUi)

    /** Reports: the hub's pages, and the pivot over one shared range. */
    val reports: ReportsHolder = ReportsHolder(host)

    /** Reports → net worth: the graph of the total over a picked span. */
    val netWorthGraph: NetWorthHolder = NetWorthHolder(host)

    /** The get started list over a budget made on this phone. */
    val getStarted: GetStartedHolder = GetStartedHolder(host, envelopes)

    /** Templates: checking and applying them, the tiles on a category page, and the priority lanes. */
    val templates: TemplatesHolder = TemplatesHolder(host)

    /** Rules: the list, the rule editor, and the names and categories the editors pick from. */
    val rules: RulesHolder = RulesHolder(host)

    /** Schedules: the pivot, a schedule's page and editor, and posting or skipping one. */
    val schedules: SchedulesHolder = SchedulesHolder(host, rules)

    /** The assistant: what the checks found, and their fixes. */
    val assistant: AssistantHolder = AssistantHolder(host, register, reconcile, bankSync, envelopes, schedules)

    /** End-of-month close out: the assistant's card and the page that settles every category. */
    val closeOut: CloseOutHolder = CloseOutHolder(host)

    /** Bank link: linking an account to a bank, and repairing a link. */
    val bankLink: BankLinkHolder = BankLinkHolder(host)

    /** Accounts: adding, editing, closing, reopening and reordering them. */
    val accounts: AccountsHolder = AccountsHolder(host)

    /** Month actions: fills, moving budget back to to budget, income auto-hold, hidden categories, and undo. */
    val month: MonthHolder = MonthHolder(host)

    /** The budget's edit mode: its boxes and keypad, fills and templates into them, and done or cancel. */
    val budgetEdit: BudgetEditHolder = BudgetEditHolder(host, envelopes)

    /** First run, and settings' add server path through the same pages. */
    val onboarding: OnboardingHolder = OnboardingHolder(host, settingsUi, servers, budgetFiles)

    /** When a return to the screen last checked whether to sync, in epoch millis; launch counts as the first. */
    internal var lastScreenSync = System.currentTimeMillis()

    /** Counts returns to the screen, so a send started on leaving can tell the person came back. */
    private var screenVisits = 0

    private var sendingWrites = false
    private var sendAgain = false

    /** Outlives this view model, so a send started as the app closes still finishes. */
    internal val leaving = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val localChange: (String) -> Unit = { id ->
        viewModelScope.launch { if (_state.value.settings.openBudgetId == id) sendWrites(id) }
    }

    init {
        library.onLocalChange = localChange
        viewModelScope.launch {
            onboarding.restore()
            reload()
            onboarding.resume()
            val id = _state.value.settings.openBudgetId ?: return@launch
            if (_state.value.locked) return@launch
            // A budget from before settings lost its experimental switch gets the switch its features call for.
            settingsUi.syncExperimental()
            autoSync(id)
        }
    }

    /**
     * The sync the app starts on its own, at launch and on coming back on screen: the banks, then the budget, so
     * the budget sync sends what they brought to the server. Left out while the last successful sync is under
     * [SyncCoordinator.AUTO_SYNC_SKIP_MS] (30 minutes) old; the accounts bar still syncs on a tap. The panel only
     * shows once a linked account starts, so a budget with none never sees it. True when it ran.
     */
    internal suspend fun autoSync(id: String): Boolean {
        if (withContext(io) { runCatching { sync.syncedRecently(id) }.getOrDefault(false) }) {
            // A background sync ran a moment ago: what it could not fetch shows as a sync on screen would show it.
            bankSync.showLast(id)
            return false
        }
        bankSync.run(id, quiet = true)
        return true
    }

    /**
     * The app came back on screen: sync as launch does, quietly, when the last successful sync is 30 minutes old
     * or more, checking at most once a minute. Edit mode and a locked budget wait, since a sync would change what
     * they show.
     */
    fun onScreenReturned() {
        screenVisits++
        val current = _state.value
        val id = current.settings.openBudgetId ?: return
        if (current.locked || current.syncing || current.bankSync.syncing || current.budgetEdit != null) return
        val now = System.currentTimeMillis()
        if (now - lastScreenSync < RETURN_SYNC_GAP_MS) return
        lastScreenSync = now
        viewModelScope.launch { autoSync(id) }
    }

    fun refresh() {
        viewModelScope.launch { reload() }
    }

    fun setGesture(active: Boolean) {
        if (active) {
            shellGate.beginGesture()
            return
        }
        if (!shellGate.gestureActive) return
        shellGate.endGesture()
        val hit = months.flushPending(gestureActive = false)
        if (hit) months.shell?.let(shellGate::offer)
        // A repaint held back by the gesture lands now, but only one for the month on screen: the gate can still hold
        // a month left since, and putting that back emptied the budget on the first scroll after coming back.
        val held = shellGate.visible?.takeIf { shell -> shell.month == months.openMonth }
        _state.update {
            it.copy(
                shell = if (hit) months.shell ?: held ?: it.shell else held ?: it.shell,
                monthReview = if (hit) months.review ?: it.monthReview else it.monthReview,
                openMonth = months.openMonth,
            )
        }
        if (!hit && months.pendingMonth == null && months.cached(months.openMonth) == null) {
            loadOpenMonth(months.openMonth)
        }
    }

    fun setRegisterGesture(active: Boolean) {
        if (active) {
            registerGate.beginGesture()
            return
        }
        if (!registerGate.gestureActive) return
        registerGate.endGesture()
        _state.update { it.copy(register = registerGate.visible ?: it.register) }
    }

    fun selectOpenMonth(month: YearMonth) {
        // Edit mode's changes belong to the month it opened on.
        if (_state.value.budgetEdit != null) return
        val gesture = shellGate.gestureActive
        val hit = months.select(month, gesture)
        // The month shown from the cache is the gate's month from now on, so a scroll's end keeps it on screen.
        if (hit) months.shell?.let(shellGate::offer)
        // A month picked on a one-month page (a category, a move, a hold) is that page's month from now on: its
        // control is the only month control showing, so the page, its figures and its saves follow it. Keeping the
        // old pin here showed this month's spending under a later month's name, and saved to the month not shown.
        _state.update {
            it.copy(
                openMonth = months.openMonth,
                pinnedMonth = if (it.pinnedMonth != null) months.openMonth else null,
                shell = if (hit) months.shell else it.shell,
                monthReview = if (hit) months.review else it.monthReview,
            )
        }
        if (!hit && !gesture) {
            loadOpenMonth(month)
        }
    }

    fun selectHomeSection(index: Int) {
        // Edit mode belongs to the budget item and holds the pivot still; leaving it anyway drops the changes.
        if (index != ScreenBar.HOME_BUDGET && _state.value.budgetEdit != null) budgetEdit.cancel()
        // Reorder mode belongs to the accounts item, so leaving it ends reorder too.
        _state.update {
            it.copy(
                homeSection = index,
                inbox = it.inbox.copy(syncNotice = it.inbox.syncNotice.takeIf { index == ScreenBar.HOME_ASSISTANT }),
                accounts = it.accounts.copy(reorder = it.accounts.reorder && index == ScreenBar.HOME_ACCOUNTS),
            )
        }
    }

    fun monthWindow(): MonthWindow = months.window

    internal fun editorMonth(): YearMonth = months.editorMonth(_state.value.pinnedMonth)

    private fun loadOpenMonth(month: YearMonth) {
        val budgetId = _state.value.settings.openBudgetId ?: return
        if (_state.value.locked) return
        _state.update { it.copy(monthLoading = month) }
        viewModelScope.launch {
            var shown = false
            val readGeneration = months.generation
            try {
                val snapshot =
                    withContext(io) {
                        val shell = library.readShell(budgetId, month) ?: return@withContext null
                        val review = library.readMonthReview(budgetId, month)
                        MonthSnapshot(month, shell, review)
                    } ?: return@launch
                if (month != months.openMonth) return@launch
                // An edit or sync landed while this read ran: read again rather than show figures from before it.
                if (readGeneration != months.generation) {
                    loadOpenMonth(month)
                    return@launch
                }
                months.applyLoaded(snapshot, shellGate.gestureActive)
                if (!shellGate.gestureActive && months.openMonth == month) {
                    shellGate.offer(snapshot.shell)
                    // The figures and the end of loading land in one update, so no frame shows the old month bare.
                    _state.update {
                        it.copy(
                            shell = months.shell,
                            monthReview = months.review,
                            openMonth = months.openMonth,
                            monthLoading = it.monthLoading.takeUnless { loading -> loading == month },
                        )
                    }
                    shown = true
                }
            } finally {
                // Only a read under way counts as loading, so the budget never sits in placeholders with nothing coming.
                if (!shown) _state.update { if (it.monthLoading == month) it.copy(monthLoading = null) else it }
            }
        }
    }

    internal fun warmMonthWindow() {
        val budgetId = _state.value.settings.openBudgetId ?: return
        if (_state.value.locked) return
        months.rebuildWindow(YearMonth.now())
        val windowMonths = months.window.months
        // Only the newest warm runs: one started before an edit would read, and cache, months from before it.
        warming?.cancel()
        warming =
            viewModelScope.launch(io) {
                val readGeneration = months.generation
                for (month in windowMonths) {
                    if (!isActive || _state.value.settings.openBudgetId != budgetId) return@launch
                    if (readGeneration != months.generation) return@launch
                    if (months.cached(month) != null) continue
                    // Warming is best effort: a month that fails here loads when it is opened.
                    val snapshot =
                        runCatching {
                            val shell = library.readShell(budgetId, month) ?: return@runCatching null
                            MonthSnapshot(month, shell, library.readMonthReview(budgetId, month))
                        }.getOrElse { return@launch } ?: continue
                    // A drop while this month was read means its figures may be from before an edit: stop here.
                    if (!months.put(snapshot, readGeneration)) return@launch
                }
            }
    }

    private var warming: Job? = null

    fun back(): Boolean {
        val current = _state.value
        if (current.registerUi.selection != null && current.confirm == null) {
            register.endSelecting()
            return true
        }
        // Back drops the filter sheet, then the search, before it leaves the account.
        if (current.registerUi.filterOpen &&
            (current.route is ShellRoute.Register || current.route is ShellRoute.Ledger) &&
            current.confirm == null
        ) {
            register.closeFilter()
            return true
        }
        if (current.registerUi.search != null && current.route is ShellRoute.Register && current.confirm == null) {
            register.closeSearch()
            return true
        }
        if (current.inbox.selection != null && current.route == ShellRoute.Home && current.confirm == null) {
            inbox.endSelecting()
            return true
        }
        if (current.accounts.reorder && current.route == ShellRoute.Home && current.confirm == null) {
            _state.update { it.copy(accounts = it.accounts.copy(reorder = false)) }
            return true
        }
        // Back with the keypad open closes it and stays in edit mode, the way back closes a keyboard.
        if (current.budgetEdit?.categoryId != null && current.route == ShellRoute.Home && current.confirm == null) {
            budgetEdit.closeKeypad()
            return true
        }
        // Back is edit mode's cancel: it leaves without saving anything changed there.
        if (current.budgetEdit != null && current.route == ShellRoute.Home && current.confirm == null) {
            budgetEdit.cancel()
            return true
        }
        if (current.confirm != null) {
            _state.update { it.copy(confirm = null) }
            return true
        }
        if (current.monthUi.fillConfirm != null) {
            _state.update { it.copy(monthUi = it.monthUi.copy(fillConfirm = null)) }
            return true
        }
        if (current.templates.confirm != null) {
            _state.update { it.copy(templates = it.templates.copy(confirm = null)) }
            return true
        }
        if (current.templates.applyPreview != null && current.route == ShellRoute.Templates) {
            _state.update { it.copy(templates = it.templates.copy(applyPreview = null)) }
            return true
        }
        if (current.accounts.forceConfirm != null) {
            _state.update { it.copy(accounts = it.accounts.copy(forceConfirm = null)) }
            return true
        }
        if (current.bankSync.unlinking != null && current.route == ShellRoute.BankSyncReport) {
            bankSync.keepLink()
            return true
        }
        if (current.route == ShellRoute.Home) return false
        if (current.route == ShellRoute.BudgetPassword && current.locked) return false
        if (current.route == ShellRoute.ConfirmReplaceBudget) {
            budgetFiles.cancelReplaceBudget()
            return true
        }
        onboarding.stepBack()?.let { return it }
        if (current.settingsReturn && current.route != ShellRoute.Settings) {
            settingsUi.returnTo()
            return true
        }
        if (current.route == ShellRoute.Create && current.shell == null) return false
        // A close out card goes back to the review it came from before the page closes.
        if (current.route is ShellRoute.CloseOut && current.closeOut.step != null) {
            closeOut.showReview()
            return true
        }
        if (current.route.isRegisterFlow() || current.route.isHomeFlow()) {
            val previous = if (history.isEmpty()) ShellRoute.Home else history.removeLast()
            // The ledger opens from a category page, so it keeps that page's month for the way back.
            val leavePin =
                previous == ShellRoute.Home ||
                    !(previous.pinsMonth() || previous is ShellRoute.Ledger)
            _state.update {
                it.copy(
                    route = previous,
                    writeError = null,
                    categoryMonth = if (previous == ShellRoute.Home) null else it.categoryMonth,
                    pinnedMonth = if (leavePin) null else it.pinnedMonth,
                )
            }
            if (leavePin && current.pinnedMonth != null && current.pinnedMonth != current.openMonth) {
                selectOpenMonth(current.openMonth)
            }
            return true
        }
        history.clear()
        _state.update {
            it.copy(
                // With no budget yet, every other page leads back to the welcome page,
                // unless a download is opening one.
                route = if (it.shell == null && it.onboarding != null && !it.syncing) ShellRoute.Welcome else ShellRoute.Home,
                createError = null,
                writeError = null,
                editError = null,
                serverError = null,
                budgetFiles = it.budgetFiles.copy(switchTarget = null, passwordError = null),
            )
        }
        return true
    }

    /**
     * The app left the screen: send what the server has not stored, then forget an ask-each-time
     * key. The screen locks at once; the key stays until the send is done, unless the person is
     * back by then and has the password screen in front of them anyway.
     */
    fun onScreenLocked() {
        val id = _state.value.settings.openBudgetId ?: return
        val visit = screenVisits
        if (sync.locksWhenAway(id) || sync.needsPassword(id)) {
            history.clear()
            _state.update {
                it.copy(
                    locked = true,
                    shell = null,
                    register = null,
                    route = ShellRoute.BudgetPassword,
                    budgetFiles = it.budgetFiles.copy(passwordError = null),
                )
            }
        }
        leaving.launch {
            withContext(io) { runCatching { sync.sendUnsent(id) } }
            if (screenVisits == visit) sync.lock(id)
        }
    }

    /**
     * Sends a write as soon as it lands. Writes made while a send is out go together in one more
     * send when it returns, so a quick run of edits does not queue a sync each.
     */
    private fun sendWrites(budgetId: String) {
        if (sendingWrites) {
            sendAgain = true
            return
        }
        sendingWrites = true
        viewModelScope.launch {
            try {
                do {
                    sendAgain = false
                    val sent = withContext(io) { runCatching { sync.sendUnsent(budgetId) }.getOrNull() }
                    // A send also brings back what other devices changed; budget edit mode repaints itself.
                    val current = _state.value
                    if (sent != null && current.settings.openBudgetId == budgetId && !current.locked && current.budgetEdit == null) {
                        months.invalidate()
                        val accountId = (current.route as? ShellRoute.Register)?.accountId
                        apply(load(accountId), accountId)
                    }
                } while (sendAgain)
            } finally {
                sendingWrites = false
            }
        }
    }

    override fun onCleared() {
        if (library.onLocalChange === localChange) library.onLocalChange = null
    }

    /**
     * The ledger: a category page's "see all" opens it filtered to [categoryId], and the accounts total opens it
     * unfiltered (null), every account's transactions together. Back returns to the page that opened it.
     */
    fun openLedger(categoryId: String? = null) {
        push(ShellRoute.Ledger(categoryId))
        // Each way in asks for a fresh view, so filters left from an earlier visit are dropped.
        _state.update {
            it.copy(
                ledger = null,
                ledgerFilters = it.ledgerFilters - LEDGER_FILTER_KEY,
                registerUi = it.registerUi.copy(filterOpen = false),
            )
        }
        loadLedger(categoryId)
    }

    /** Clears the ledger's category filter in place, so back still returns to the page that opened it. */
    fun clearLedgerFilter() = setLedgerCategory(null)

    /** Reads the ledger for [categoryId] in place of its category now, from the filter sheet; null shows them all. */
    fun setLedgerCategory(categoryId: String?) {
        val route = _state.value.route as? ShellRoute.Ledger ?: return
        if (route.categoryId == categoryId) return
        _state.update { it.copy(route = ShellRoute.Ledger(categoryId), ledger = null) }
        loadLedger(categoryId)
    }

    /** The ledger's sheet changed its filters: the category reads the ledger again, the rest only narrow it. */
    fun setLedgerFilter(filter: LedgerFilter) {
        register.setFilter(filter.copy(categoryIds = emptySet()))
        val route = _state.value.route as? ShellRoute.Ledger ?: return
        val picked = filter.categoryIds.firstOrNull { it != route.categoryId } ?: filter.categoryIds.firstOrNull()
        setLedgerCategory(picked)
    }

    /** The ledger's clear: every filter off, its category too. */
    fun clearLedgerFilters() {
        register.clearFilter()
        clearLedgerFilter()
    }

    /** Reads the ledger, filtered to [categoryId] when set. A read for a filter since changed is dropped. */
    fun loadLedger(categoryId: String?) {
        val budgetId = _state.value.settings.openBudgetId ?: return
        viewModelScope.launch {
            val page = withContext(io) { library.readLedger(budgetId, categoryId) }
            _state.update {
                if ((it.route as? ShellRoute.Ledger)?.categoryId != categoryId) it else it.copy(ledger = page)
            }
        }
    }

    fun openReviewCategory(categoryId: String) {
        push(ShellRoute.ReviewCategory(categoryId))
        loadCategoryMonth(categoryId)
    }

    /** Reads [categoryId]'s transactions in the open month: the review list, and the category page's recent. */
    fun loadCategoryMonth(categoryId: String) {
        val budgetId = _state.value.settings.openBudgetId ?: return
        val month = _state.value.openMonth
        viewModelScope.launch {
            val page = withContext(io) { library.readCategoryMonth(budgetId, categoryId, month) }
            _state.update { it.copy(categoryMonth = page) }
        }
    }

    fun setNetWorthIncludeOffBudget(include: Boolean) {
        settingsUi.save(_state.value.settings.copy(netWorthIncludeOffBudget = include))
        refreshNetWorth()
    }

    fun confirmWrite() {
        val pending = _state.value.confirm ?: return
        val inboxAccount =
            when (val retry = pending.retry) {
                is ForcedWrite.Category -> retry.transactionId
                is ForcedWrite.Categories -> retry.assignments.keys.firstOrNull()
                is ForcedWrite.Deletes -> retry.transactionIds.firstOrNull()
                is ForcedWrite.Merge -> retry.transactionIds.firstOrNull()
                else -> null
            }?.let { id ->
                _state.value.shell
                    ?.inbox
                    ?.firstOrNull { it.id == id }
                    ?.accountId
            }
        val accountId = openAccountId() ?: _state.value.categoryTarget?.accountId ?: inboxAccount ?: return
        // A write confirmed from the picker or the inbox itself goes back home, not to a register.
        val stay = _state.value.route !is ShellRoute.PickCategory && _state.value.route !is ShellRoute.Home
        launchWrite { id ->
            val result =
                withContext(io) {
                    when (val retry = pending.retry) {
                        is ForcedWrite.Save -> library.saveTransaction(id, retry.draft)
                        is ForcedWrite.Delete -> library.deleteTransaction(id, retry.transactionId, true)
                        is ForcedWrite.Deletes -> library.deleteTransactions(id, retry.transactionIds, true)
                        is ForcedWrite.Category ->
                            library.setTransactionCategory(id, retry.transactionId, retry.categoryId, true)
                        is ForcedWrite.Categories -> library.setTransactionsCategory(id, retry.assignments, true)
                        is ForcedWrite.Split -> library.splitTransaction(id, retry.transactionId, retry.parts, true)
                        is ForcedWrite.Unsplit -> library.unsplitTransaction(id, retry.transactionId, true)
                        is ForcedWrite.Cleared ->
                            library.setTransactionsCleared(id, retry.transactionIds, retry.cleared, true)
                        is ForcedWrite.Merge -> library.mergeTransactions(id, retry.transactionIds, true)
                    }
                }
            when (pending.retry) {
                is ForcedWrite.Save -> host.toastFor(result, ToastCopy.TRANSACTION_SAVED, ToastCopy.TRANSACTION_SAVE_FAILED)
                is ForcedWrite.Delete -> host.toastFor(result, ToastCopy.TRANSACTION_DELETED, ToastCopy.TRANSACTION_DELETE_FAILED)
                is ForcedWrite.Deletes -> host.toastFor(result, ToastCopy.TRANSACTIONS_DELETED, ToastCopy.TRANSACTION_DELETE_FAILED)
                is ForcedWrite.Merge -> host.toastFor(result, ToastCopy.TRANSACTIONS_MERGED, ToastCopy.MERGE_FAILED)
                else -> Unit
            }
            publish(result, accountId, stay)
        }
    }

    /** Takes [id]'s toast down, unless a newer one has already replaced it. */
    fun dismissToast(id: Long) {
        _state.update { if (it.toast?.id == id) it.copy(toast = null) else it }
    }

    /** A toast's button: undo runs the same undo as the menu's. */
    fun onToastAction(toast: Toast) {
        dismissToast(toast.id)
        when (toast.action) {
            ToastAction.Undo -> month.undo()
            null -> Unit
        }
    }

    fun dismissConfirm() {
        _state.update { it.copy(confirm = null) }
    }

    /**
     * Reads the whole shell again. A sync, a return to the app or a settings change keeps the month the person is on;
     * only a budget opened, switched or closed starts again on the calendar month.
     */
    internal suspend fun reload() {
        val openId = withContext(io) { library.settings().openBudgetId }
        if (openId == null || openId != monthsBudgetId) {
            monthsBudgetId = openId
            val calendar = YearMonth.now()
            months.reset(calendar)
            _state.update { it.copy(openMonth = calendar, pinnedMonth = null) }
        } else {
            // What came in can change any month, so every cached one reads again; the open one does just below.
            months.invalidate()
        }
        val accountId = (_state.value.route as? ShellRoute.Register)?.accountId
        apply(load(accountId), accountId)
    }

    /** Shows [route] in place of the current page, so back skips the page it replaces. */
    internal fun replaceRoute(route: ShellRoute) {
        _state.update { it.copy(route = route, writeError = null, confirm = null) }
    }

    internal fun push(route: ShellRoute) {
        val pins = route.pinsMonth()
        _state.update {
            history.addLast(it.route)
            it.copy(
                route = route,
                writeError = null,
                confirm = null,
                pinnedMonth = if (pins) it.pinnedMonth ?: it.openMonth else it.pinnedMonth,
            )
        }
    }

    private fun refreshNetWorth() {
        val budgetId = _state.value.settings.openBudgetId ?: return
        val include = _state.value.settings.netWorthIncludeOffBudget
        viewModelScope.launch {
            val page = withContext(io) { library.readNetWorth(budgetId, include) }
            _state.update { it.copy(netWorth = page) }
        }
    }

    internal fun launchWrite(block: suspend (String) -> Unit) {
        if (writing) return
        val budgetId = _state.value.settings.openBudgetId ?: return
        writing = true
        _state.update { it.copy(writing = true) }
        viewModelScope.launch {
            try {
                block(budgetId)
            } finally {
                writing = false
                _state.update { it.copy(writing = false) }
            }
        }
    }

    internal suspend fun publish(
        result: WriteResult,
        accountId: String,
        stayOnRegister: Boolean,
    ) {
        when (result) {
            is WriteResult.Saved -> {
                // Edits started from the inbox go back to it, not to the account's register.
                val toRegister = stayOnRegister && !_state.value.editFromHome
                // A transaction added or fixed from a reconcile goes back to that reconcile.
                val toReconcile = toRegister && history.lastOrNull() == ShellRoute.Reconcile(accountId)
                _state.update { it.copy(editFromHome = false, newTransactionPrefill = null) }
                if (toReconcile) {
                    history.clear()
                    history.addLast(ShellRoute.Home)
                    history.addLast(ShellRoute.Register(accountId))
                    _state.update {
                        it.copy(
                            route = ShellRoute.Reconcile(accountId),
                            writeError = null,
                            confirm = null,
                            registerUi = it.registerUi.copy(selection = null),
                        )
                    }
                    apply(load(accountId), accountId)
                    reconcile.reload(accountId)
                    return
                }
                if (toRegister) {
                    history.clear()
                    history.addLast(ShellRoute.Home)
                    _state.update {
                        it.copy(
                            route = ShellRoute.Register(accountId),
                            writeError = null,
                            confirm = null,
                            registerUi = it.registerUi.copy(selection = null),
                        )
                    }
                } else if (history.lastOrNull() is ShellRoute.ReportDrill) {
                    // A transaction fixed from a drilled spending report goes back to that page, which reads itself again.
                    val drill = history.removeLast()
                    _state.update { it.copy(route = drill, writeError = null, confirm = null, categoryTarget = null) }
                } else {
                    history.clear()
                    _state.update {
                        it.copy(route = ShellRoute.Home, writeError = null, confirm = null, categoryTarget = null)
                    }
                }
                apply(load(accountId), accountId)
            }
            is WriteResult.Rejected -> _state.update { it.copy(writeError = result.reason, confirm = null) }
            is WriteResult.Confirm -> _state.update { it.copy(confirm = result, writeError = null) }
        }
    }

    internal suspend fun load(accountId: String?): Loaded =
        withContext(io) {
            val settings = library.settings()
            val budgets = library.list()
            val budgetId = settings.openBudgetId
            val locked = budgetId != null && sync.needsPassword(budgetId)
            val viewMonth = editorMonth()
            val shell = if (budgetId == null || locked) null else library.readShell(budgetId, viewMonth)
            val schedules =
                if (budgetId == null || locked) {
                    emptyList()
                } else {
                    library.readSchedules(budgetId)
                }
            val scheduleDetails =
                (_state.value.route as? ShellRoute.ScheduleDetails)?.let { route ->
                    if (budgetId == null || locked) null else library.readScheduleDetails(budgetId, route.scheduleId)
                }
            val register =
                if (budgetId != null && accountId != null && !locked) {
                    library.readRegister(budgetId, accountId)
                } else {
                    null
                }
            val reviewMonth = _state.value.openMonth
            val monthReview =
                if (budgetId == null || locked) {
                    null
                } else {
                    library.readMonthReview(budgetId, reviewMonth)
                }
            val netWorth =
                if (budgetId == null || locked) {
                    null
                } else {
                    library.readNetWorth(budgetId, settings.netWorthIncludeOffBudget)
                }
            val status = if (budgetId == null) "" else sync.status(budgetId)
            val conflicts = if (budgetId == null || locked) emptyList() else sync.conflicts(budgetId)
            val bankLinked =
                budgetId != null &&
                    accountId != null &&
                    !locked &&
                    library.bankLinked(budgetId, accountId)
            val formatPrefs =
                if (budgetId == null || locked) {
                    FormatPrefs()
                } else {
                    library.readFormatPrefs(budgetId)
                }
            val cloudFileId =
                if (budgetId == null || locked) {
                    null
                } else {
                    library
                        .useDatabase(budgetId) { session ->
                            app.duenorth.budget.core.SyncSchema
                                .state(session, "cloudFileId")
                        }?.takeIf { it.isNotBlank() }
                }
            Loaded(
                settings,
                budgets,
                shell,
                register,
                schedules,
                scheduleDetails,
                monthReview,
                netWorth,
                locked,
                status,
                conflicts,
                bankLinked,
                formatPrefs,
                cloudFileId,
                if (budgetId == null || locked) null else library.undoLabel(budgetId),
            )
        }

    internal fun apply(
        loaded: Loaded,
        accountId: String?,
    ) {
        if (loaded.shell != null) shellGate.offer(loaded.shell)
        if (loaded.register != null) registerGate.offer(loaded.register)
        _state.update { current ->
            val shell = if (loaded.locked || shellGate.gestureActive) current.shell else loaded.shell
            val visibleShell = if (loaded.locked) null else shell
            val register =
                when {
                    loaded.locked -> null
                    accountId == null -> current.register
                    registerGate.gestureActive -> current.register
                    else -> loaded.register
                }
            val route =
                when {
                    loaded.locked -> ShellRoute.BudgetPassword
                    visibleShell == null && current.route == ShellRoute.Home ->
                        if (loaded.budgets.isEmpty()) onboarding.route(current.onboarding?.progress) else ShellRoute.Create
                    else -> current.route
                }
            val reviewMonth =
                if (current.monthReview == null && loaded.shell != null) {
                    loaded.shell.month
                } else {
                    current.openMonth
                }
            if (visibleShell != null && !shellGate.gestureActive) {
                months.applyLoaded(
                    MonthSnapshot(visibleShell.month, visibleShell, loaded.monthReview),
                    gestureActive = false,
                )
            }
            current.copy(
                loading = false,
                onboarding =
                    when {
                        loaded.budgets.isNotEmpty() -> current.onboarding.takeIf { route.isOnboarding() }
                        else -> current.onboarding ?: OnboardingUi(OnboardingProgress())
                    },
                settings = loaded.settings,
                budgets = loaded.budgets,
                shell = visibleShell,
                register = register,
                inbox = visibleShell?.let { current.inbox.keptTo(it.inbox) } ?: current.inbox,
                schedules = loaded.schedules,
                route = route,
                settingsReturn = current.settingsReturn && route != ShellRoute.Home,
                openMonth = reviewMonth,
                monthReview = loaded.monthReview,
                netWorth = loaded.netWorth,
                locked = loaded.locked,
                syncStatus = loaded.status,
                conflicts = loaded.conflicts,
                remoteFiles = sync.remoteFiles,
                signedIn = sync.signedIn(),
                registerBankLinked = loaded.bankLinked,
                formatPrefs = loaded.formatPrefs,
                budgetMethod = loaded.formatPrefs.budgetType,
                cloudFileId = loaded.cloudFileId,
                undoLabel = loaded.undoLabel,
                schedulesUi =
                    current.schedulesUi.copy(
                        details =
                            (route as? ShellRoute.ScheduleDetails)?.let { open ->
                                (loaded.scheduleDetails ?: current.schedulesUi.details)?.takeIf { it.summary.id == open.scheduleId }
                            },
                    ),
            )
        }
        if (!loaded.locked && loaded.shell != null) {
            warmMonthWindow()
            // The checks read the whole budget, so they run after the screen has what it needs.
            assistant.load()
            closeOut.loadSummary()
        }
        getStarted.retireFinished()
    }

    /**
     * Repaints the open month after a month action or undo, drops other cached months
     * (a fill or hold changes every later month), then syncs and repaints again.
     */
    internal suspend fun afterMonthWrite(budgetId: String) {
        repaintMonth(budgetId)
        withContext(io) { runCatching { sync.sendUnsent(budgetId) } }
        repaintMonth(budgetId)
    }

    private suspend fun repaintMonth(budgetId: String) {
        val month = editorMonth()
        // Dropped before the read, so a warm already under way stops instead of caching months from before the write.
        months.invalidate()
        val loaded =
            withContext(io) {
                val shell = library.readShell(budgetId, month) ?: return@withContext null
                MonthSnapshot(month, shell, library.readMonthReview(budgetId, month))
            }
        if (loaded != null) {
            shellGate.offer(loaded.shell)
            if (!shellGate.gestureActive) months.applyLoaded(loaded, gestureActive = false)
        }
        mutate { current ->
            val open = loaded != null && !shellGate.gestureActive
            current.copy(
                shell = if (open) loaded!!.shell else current.shell,
                monthReview = if (open && current.pinnedMonth == null) loaded!!.review else current.monthReview,
                undoLabel = library.undoLabel(budgetId),
            )
        }
        warmMonthWindow()
    }

    private fun ShellRoute.isRegisterFlow(): Boolean =
        this is ShellRoute.Register ||
            this is ShellRoute.EditTransaction ||
            this is ShellRoute.PickCategory ||
            this is ShellRoute.Reconcile ||
            this is ShellRoute.ImportPreviewRoute ||
            this is ShellRoute.ImportReviewRoute

    private fun ShellRoute.isHomeFlow(): Boolean =
        this is StackRoute ||
            this is ShellRoute.ReviewCategory ||
            pinsMonth() ||
            this is ShellRoute.ManageCategories

    /** Editors of one month keep that month while the person swipes elsewhere. */
    private fun ShellRoute.pinsMonth(): Boolean =
        this is ShellRoute.CategoryBudget ||
            this is ShellRoute.MoveCategory ||
            this is ShellRoute.CoverCategory ||
            this is ShellRoute.HoldMonth ||
            this is ShellRoute.ToBudget

    internal data class Loaded(
        val settings: PhoneSettings,
        val budgets: List<BudgetSummary>,
        val shell: MonthShell?,
        val register: RegisterPage?,
        val schedules: List<ScheduleSummary>,
        val scheduleDetails: ScheduleDetails?,
        val monthReview: MonthReviewPage?,
        val netWorth: NetWorthPage?,
        val locked: Boolean,
        val status: String,
        val conflicts: List<BudgetConflict>,
        val bankLinked: Boolean = false,
        val formatPrefs: FormatPrefs = FormatPrefs(),
        val cloudFileId: String? = null,
        val undoLabel: String? = null,
    )

    companion object {
        const val OPEN_ID_RETURN = "duenorth://oauth"

        internal fun isOpenIdReturn(callbackUrl: String): Boolean {
            val uri = android.net.Uri.parse(callbackUrl)
            val expected = android.net.Uri.parse(OPEN_ID_RETURN)
            return uri.scheme.equals(expected.scheme, ignoreCase = true) && uri.host.equals(expected.host, ignoreCase = true)
        }

        fun factory(
            library: BudgetLibrary,
            sync: SyncCoordinator,
            developerMode: Boolean = false,
            onBackgroundSyncHours: (Int) -> Unit = {},
        ): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    @Suppress("UNCHECKED_CAST")
                    return ShellViewModel(
                        library,
                        sync,
                        developerMode = developerMode,
                        onBackgroundSyncHours = onBackgroundSyncHours,
                    ) as T
                }
            }
    }
}

/** The shortest gap between two syncs the screen starts on its own, as when the app comes back. */
private const val RETURN_SYNC_GAP_MS = 60_000L
