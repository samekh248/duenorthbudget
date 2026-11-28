package app.duenorth.budget

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import app.duenorth.budget.core.LedgerFilter
import app.duenorth.budget.core.RegisterCopy
import app.duenorth.budget.core.RegisterEntry
import app.duenorth.budget.core.SimpleFinError
import app.duenorth.budget.design.components.MetroMenuItem

// The pages of accounts, their registers and transactions, import and bank links, each wired to the view model. DueNorthApp picks one per route.

@Composable
internal fun BankSyncReportRoute(
    state: ShellUiState,
    model: ShellViewModel,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val unlinking = state.bankSync.unlinking
    if (unlinking != null) {
        BankSyncUnlinkScreen(unlinking, model.bankSync::unlink, model.bankSync::keepLink, modifier)
        return
    }
    BankSyncReportScreen(
        state.bankSync.panel,
        modifier,
        // The bank's own connection is mended at SimpleFIN Bridge; a token or a lost account on the bank link.
        onSimpleFin = { openWebPage(context, SimpleFinError.BRIDGE_URL) },
        onFix = model.bankLink::repair,
        onUnlink = model.bankSync::askUnlink,
        onReconnect = { openWebPage(context, SimpleFinError.BRIDGE_URL) },
        onSyncAgain = model.bankSync::syncAll,
    )
}

@Composable
internal fun RegisterRoute(
    route: ShellRoute.Register,
    state: ShellUiState,
    model: ShellViewModel,
    onImportFile: (accountId: String) -> Unit,
    modifier: Modifier,
) {
    val page = state.register
    if (page == null) {
        if (state.loading) Placeholder()
    } else {
        RegisterScreen(
            page = page,
            onGesture = model::setRegisterGesture,
            onOpen = model.register::openEdit,
            selection = state.registerUi.selection,
            onSelect = model.register::startSelecting,
            onToggleSelected = model.register::toggleSelected,
            onAdd = model.register::openNew,
            onReconcile = model.reconcile::open,
            onImportFile = {
                onImportFile(route.accountId)
            },
            modifier = modifier,
            onMatch = { model.register.match(it, stayOnRegister = true) },
            onNotAMatch = { model.register.notAMatch(it, stayOnRegister = true) },
            search = state.registerUi.search,
            onSearch = model.register::setSearch,
            focus = state.registerUi.focus,
            onFocused = model.register::focusShown,
            filter = state.ledgerFilters[registerFilterKey(route.accountId)] ?: LedgerFilter.NONE,
            onFilter = model.register::setFilter,
            filterOpen = state.registerUi.filterOpen,
            onEditFilter = model.register::toggleFilter,
            onClearFilter = model.register::clearFilter,
            // Long-press shows the row's menu, select first, as the inbox's does.
            rowMenu = { row ->
                listOfNotNull(
                    MetroMenuItem(RowMenuCopy.SELECT, "register-menu-select") { model.register.startSelecting(row.id) },
                    MetroMenuItem(RowMenuCopy.EDIT, "register-menu-edit") { model.register.openEdit(row.id) },
                    if (row.reconciled) {
                        null
                    } else if (row.cleared) {
                        MetroMenuItem(RegisterCopy.UNCLEAR, "register-menu-unclear") { model.register.setCleared(row.id, false) }
                    } else {
                        MetroMenuItem(RegisterCopy.CLEAR, "register-menu-clear") { model.register.setCleared(row.id, true) }
                    },
                    MetroMenuItem(RegisterCopy.SCHEDULE, "register-menu-schedule") {
                        model.schedules.createFromTransaction(row.id)
                    }.takeIf { row.transferId == null },
                    destructiveItem(RegisterCopy.DELETE, "register-menu-delete") { model.register.delete(row.id) },
                )
            },
        )
    }
}

@Composable
internal fun ImportFilePreviewRoute(
    state: ShellUiState,
    model: ShellViewModel,
    modifier: Modifier,
) {
    val preview = state.import.preview
    if (preview == null) {
        Placeholder()
    } else {
        ImportPreviewScreen(
            preview = preview,
            error = state.import.error,
            onConfirm = model.import::confirm,
            onCancel = model.import::cancel,
            modifier = modifier,
        )
    }
}

@Composable
internal fun ImportedReviewRoute(
    state: ShellUiState,
    model: ShellViewModel,
    modifier: Modifier,
) {
    val review = state.import.review
    if (review == null) {
        Placeholder()
    } else {
        ImportReviewScreen(
            page = review,
            error = state.import.error,
            onCategory = model.import::setReviewCategory,
            onDone = model.import::finishReview,
            modifier = modifier,
        )
    }
}

@Composable
internal fun EditTransactionRoute(
    route: ShellRoute.EditTransaction,
    state: ShellUiState,
    model: ShellViewModel,
    modifier: Modifier,
) {
    val page = state.register
    if (page == null) {
        Placeholder()
    } else {
        val prefill = state.newTransactionPrefill.takeIf { route.transactionId == null }
        TransactionForm(
            page = page,
            row = page.rows.firstOrNull { it.id == route.transactionId },
            initialDate = prefill?.dateIso ?: state.today,
            initialAmountMinor = prefill?.amountMinor,
            chooseAccount = state.editFromHome,
            error = state.writeError,
            onSave = model.register::submit,
            modifier = modifier,
            dateFormat = state.formatPrefs.dateFormat,
            numberFormat = state.formatPrefs.numberFormat,
            hideFraction = state.formatPrefs.hideFraction,
            payees = PayeeTypeAhead.names(state.payees.rows),
            savedSplits = state.shell?.savedSplits.orEmpty(),
            onSaveSplit = model.register::saveSplit,
        )
    }
}

@Composable
internal fun PickCategoryRoute(
    state: ShellUiState,
    model: ShellViewModel,
    modifier: Modifier,
) {
    val target = state.categoryTarget
    if (target == null) {
        if (state.loading) Placeholder()
    } else {
        CategoryPickerScreen(
            target = target,
            error = state.writeError,
            onPick = model.register::submitCategory,
            modifier = modifier,
        )
    }
}

@Composable
internal fun ReconcileRoute(
    state: ShellUiState,
    model: ShellViewModel,
    modifier: Modifier,
) {
    val register = state.register
    if (register == null) {
        Placeholder()
    } else {
        ReconcileRegisterScreen(
            register = register,
            page = state.reconcile.page,
            error = state.reconcile.error,
            onGesture = model::setRegisterGesture,
            onStart = model.reconcile::start,
            onToggle = model.reconcile::toggleCleared,
            onSetCleared = model.reconcile::setCleared,
            onFlip = model.reconcile::flip,
            onOpen = model.register::openEdit,
            onAddMissing = model.reconcile::addMissing,
            onFinish = model.reconcile::finish,
            onCancel = model.reconcile::cancel,
            modifier = modifier,
            today = RegisterEntry.parseDate(state.today) ?: RegisterEntry.parseDate(RegisterEntry.todayIso())!!,
        )
    }
}

@Composable
internal fun EditAccountRoute(
    route: ShellRoute.EditAccount,
    state: ShellUiState,
    model: ShellViewModel,
    modifier: Modifier,
) {
    val detail = state.accounts.detail
    if (detail == null || detail.id != route.accountId) {
        Placeholder()
    } else {
        EditAccountScreen(
            detail,
            state.editError,
            model.accounts::submitEdit,
            modifier,
            decimals = state.shell?.currency?.decimals ?: 2,
        )
    }
}

@Composable
internal fun CloseAccountRoute(
    route: ShellRoute.CloseAccount,
    state: ShellUiState,
    model: ShellViewModel,
    modifier: Modifier,
) {
    val detail = state.accounts.detail
    val shell = state.shell
    val force = state.accounts.forceConfirm
    when {
        detail == null || shell == null || detail.id != route.accountId -> Placeholder()
        force != null ->
            ForceCloseConfirmScreen(force, model.accounts::confirmForceClose, model.accounts::keep, modifier)
        else ->
            CloseAccountScreen(
                account = detail,
                others = state.accounts.list,
                categories = state.categories,
                currency = shell.currency,
                error = state.editError,
                onClose = { destination, category -> model.accounts.submitClose(destination, category) },
                onForceClose = { model.accounts.submitClose(null, null, forced = true) },
                modifier = modifier,
            )
    }
}

@Composable
internal fun BankLinkRoute(
    route: ShellRoute.BankLink,
    state: ShellUiState,
    model: ShellViewModel,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val ui = state.bankLink
    val shell = state.shell
    if (ui == null || shell == null || ui.accountId != route.accountId) {
        Placeholder()
    } else {
        BankLinkScreen(
            ui = ui,
            currency = shell.currency,
            onProvider = model.bankLink::pickProvider,
            onToken = model.bankLink::sendSimpleFinToken,
            onCountry = model.bankLink::findGoCardlessBanks,
            onInstitution = model.bankLink::startGoCardless,
            onOpenBank = { url -> openWebPage(context, url) },
            onSignedIn = model.bankLink::checkGoCardless,
            onLink = model.bankLink::link,
            onRemove = model.bankLink::remove,
            modifier = modifier,
            onNewToken = model.bankLink::replaceSimpleFinToken,
        )
    }
}
