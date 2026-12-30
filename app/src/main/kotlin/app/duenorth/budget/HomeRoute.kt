package app.duenorth.budget

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import app.duenorth.budget.core.FindingAction
import app.duenorth.budget.core.FormatOptions
import app.duenorth.budget.core.PinnedCategories
import app.duenorth.budget.core.SimpleFinError

// The pages of the home pivot, each wired to the view model. DueNorthApp picks one per route.

@Composable
internal fun HomeRoute(
    state: ShellUiState,
    model: ShellViewModel,
    modifier: Modifier,
) {
    val context = LocalContext.current
    HomePivot(
        shell = state.editingShell(),
        loading = state.loading,
        openMonth = state.openMonth,
        monthLoading = state.monthLoading == state.openMonth,
        monthWindow = model.monthWindow(),
        initialSection = state.homeSection,
        onGesture = model::setGesture,
        onSection = model::selectHomeSection,
        onAccount = model.register::openAccount,
        onAllAccounts = if (state.shell == null) null else ({ model.openLedger() }),
        accountsReorder = state.accounts.reorder,
        onMoveAccount = model.accounts::move,
        getStarted = state.getStarted(),
        onGetStarted = model.getStarted::open,
        onHideGetStarted = model.getStarted::hide,
        assistant = state.assistant,
        onAssistant = { finding, action ->
            // A bank's lapsed sign-in is mended at SimpleFIN Bridge, in the browser.
            if (action == FindingAction.OpenSimpleFin) {
                openWebPage(context, SimpleFinError.BRIDGE_URL)
            } else {
                model.assistant.act(finding, action)
            }
        },
        onAssistantMore = model.assistant::toggleExpanded,
        closeOut = state.closeOut.summary?.let { CloseOutCard(it, state.closeOut.summaryClosed) },
        onCloseOut = model.closeOut::open,
        pinnedCategories = PinnedCategories.ids(state.settings, state.settings.openBudgetId),
        onInbox = model.inbox::openPicker,
        onAcceptInbox = model.inbox::accept,
        inboxFiled = state.inbox.filed,
        onInboxFiledShown = model.inbox::filedShown,
        inboxSelection = state.inbox.selection,
        onInboxToggle = model.inbox::toggleSelected,
        inboxLead = state.inbox.lead,
        inboxNotice = state.inbox.syncNotice,
        inboxActions =
            remember(model) {
                InboxActions(
                    onDetails = model.inbox::openDetails,
                    onSchedule = model.schedules::createFromTransaction,
                    onDelete = model.inbox::delete,
                    onOpenAccount = model.register::openAccount,
                    onMatch = { model.register.match(it, stayOnRegister = false) },
                    onNotAMatch = { model.register.notAMatch(it, stayOnRegister = false) },
                    onSelect = model.inbox::startSelectingWith,
                    onTransfer = model.inbox::makeTransfer,
                    onMatchTransfer = model.inbox::matchTransfer,
                    onSplit = model.inbox::applySplit,
                )
            },
        netWorth = state.netWorth,
        onNetWorth = model.netWorthGraph::open,
        onMonthReview = model.reports::openMonthReview,
        onReport = model.reports::open,
        modifier = modifier,
        onSelectMonth = model::selectOpenMonth,
        onBudgetCategory = if (state.shell == null) null else model.envelopes::openBudget,
        // Tapping to budget opens edit mode; in edit mode it opens the breakdown.
        onToBudget = if (state.shell == null) null else model.budgetEdit::start,
        showAhead = state.freeAfterPlansOn,
        distribute =
            DistributeActions(
                menu = state.templates.distribute,
                onOpen = if (state.shell == null) null else model.templates::openDistribute,
                onPick = model.templates::distribute,
                onDismiss = model.templates::closeDistribute,
            ),
        budgetEdit = state.budgetEdit,
        budgetEditActions =
            remember(model) {
                BudgetEditActions(
                    onFocus = model.budgetEdit::focusBox,
                    onKey = model.budgetEdit::typeKey,
                    onCover = model.budgetEdit::coverBox,
                    onAll = model.budgetEdit::allToBudgetBox,
                    onDone = model.budgetEdit::doneBox,
                    onAvailable = { id ->
                        if (model.budgetEdit.doneBox()) model.envelopes.openMoveFrom(id)
                    },
                    // The breakdown reads the saved month, not edit mode's changes.
                    onToBudget = null,
                )
            },
        editError = state.editError,
        formatOptions =
            FormatOptions(
                hideFraction = state.formatPrefs.hideFraction,
                numberFormat = state.formatPrefs.numberFormat,
            ),
    )
}
