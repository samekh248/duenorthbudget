package app.duenorth.budget

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import app.duenorth.budget.core.BankLinkCopy
import app.duenorth.budget.core.BankReconnect
import app.duenorth.budget.core.BankReconnectCopy
import app.duenorth.budget.core.BankSyncFailure
import app.duenorth.budget.core.BankSyncFix
import app.duenorth.budget.design.components.AppGlyph
import app.duenorth.budget.design.components.AppGlyphIcon
import app.duenorth.budget.design.components.MetroButton
import app.duenorth.budget.design.components.MetroButtonGrid
import app.duenorth.budget.design.components.MetroText
import app.duenorth.budget.design.metroTilt
import app.duenorth.budget.design.theme.Metro
import app.duenorth.budget.design.theme.MetroDimens

/** A bank sync's progress and outcome: the failed sync's tile and its full page show it. */
data class BankSyncUi(
    val running: Boolean = true,
    /** The linked account fetching now; null until the first one starts. */
    val accountName: String? = null,
    /** Every linked account this sync has started, in order. */
    val started: List<String> = emptyList(),
    val failures: List<BankSyncFailure> = emptyList(),
    /** Bank sync as a whole could not run. */
    val error: String? = null,
)

object BankSyncCopy {
    const val SYNCING = "syncing"
    const val RETRY = "retry"
    const val DISMISS = "dismiss"
    const val CLOSE = "×"
    const val DETAILS = "details"
    const val TITLE = "bank sync"
    const val SYNCED = "synced"
    const val FAILED_LABEL = "failed"
    const val FAILED_HEADING = "didn't sync"
    const val SYNCING_HEADING = "syncing now"
    const val WAITING = "syncing…"
    const val ALL_SYNCED = "every linked account synced"
    const val NONE_STARTED = "no linked account was reached"
    const val UNAVAILABLE = "bank sync needs the server: sign in and try again"
    const val FAILED = "bank sync did not finish"
    const val FINISHED_WITH_ERRORS = "sync had errors"
    const val SYNCING_BANKS = "syncing banks"
    const val FIX_SIMPLEFIN = "fix at SimpleFIN"
    const val FIX_TOKEN = "new setup token"
    const val FIX_RELINK = "link again"
    const val UNLINK = "unlink"

    /** The unlink question's title, naming the account. */
    fun unlinkTitle(accountName: String) = "$UNLINK $accountName"

    /** The button that mends a failed account in the app, beside SimpleFIN's own, or null when the app can't. */
    fun fix(fix: BankSyncFix?) =
        when (fix) {
            BankSyncFix.TOKEN -> FIX_TOKEN
            BankSyncFix.RELINK -> FIX_RELINK
            BankSyncFix.SIMPLEFIN, BankSyncFix.SIGN_IN, null -> null
        }

    /**
     * Whether a failed account offers SimpleFIN Bridge: every one does, since a lapsed bank sign-in there is behind
     * most failures whatever SimpleFIN called them, except when the budget server itself wants a new sign-in.
     */
    fun atSimpleFin(failure: BankSyncFailure) = failure.fix != BankSyncFix.SIGN_IN

    fun failure(failure: BankSyncFailure) = "${failure.accountName}: ${failure.message}"

    fun more(count: Int) = "and $count more"

    fun syncedOf(
        synced: Int,
        total: Int,
    ) = "$synced of $total synced"
}

/**
 * The failed sync's full page, laid out as a schedule's details are: the accounts section line, the
 * page's name, how many accounts synced and failed, then a ledger per outcome with each account and
 * what happened to it, with the button that mends it when there is one. Follows a retry live.
 */
@Composable
fun BankSyncReportScreen(
    ui: BankSyncUi?,
    modifier: Modifier = Modifier,
    /** A failed account's fix at SimpleFIN Bridge, where the bank's connection is mended. */
    onSimpleFin: (BankSyncFailure) -> Unit = {},
    /** A failed account's fix in the app: a new setup token, or linking again. */
    onFix: (BankSyncFailure) -> Unit = {},
    /** A failed account's unlink: its bank link goes, the account and its transactions stay. */
    onUnlink: (BankSyncFailure) -> Unit = {},
    /** Opens SimpleFIN Bridge for a bank whose sign-in lapsed. */
    onReconnect: (BankReconnect) -> Unit = {},
    /** Sync again, once the bank is signed in to again. */
    onSyncAgain: () -> Unit = {},
) {
    val colors = Metro.colors
    val failures = ui?.failures.orEmpty().associateBy { it.accountName }
    val names = (ui?.started.orEmpty() + failures.keys).distinct()
    val failed = names.filter { it in failures }
    val fetching = ui?.accountName?.takeIf { ui.running && it !in failures }
    val synced = names.filter { it !in failures && it != fetching }
    val reconnects = if (ui?.running == true) emptyList() else BankReconnect.of(ui?.failures.orEmpty())
    val waiting = reconnects.flatMap { it.accountNames }.toSet()
    LazyColumn(
        modifier
            .fillMaxSize()
            .background(colors.background)
            .padding(horizontal = MetroDimens.Gutter)
            .testTag("bank-sync-report"),
    ) {
        item(key = "title") { MetroText(BankSyncCopy.TITLE, Metro.typography.header, maxLines = 1) }
        item(key = "totals") {
            Row(Modifier.fillMaxWidth().padding(top = MetroDimens.Row, bottom = MetroDimens.Grid)) {
                BudgetTotal(
                    label =
                        when {
                            ui == null -> BankSyncCopy.ALL_SYNCED
                            ui.running -> BankSyncCopy.SYNCING_BANKS
                            else -> ui.error ?: BankSyncCopy.FINISHED_WITH_ERRORS
                        },
                    amount = BankSyncCopy.syncedOf(synced.size, names.size),
                    amountColor = Metro.accent.text,
                    amountTag = "bank-sync-report-synced",
                    modifier = Modifier.weight(1f),
                )
                BudgetTotal(
                    label = BankSyncCopy.FAILED_LABEL,
                    amount = failed.size.toString(),
                    amountColor = if (failed.isEmpty()) colors.foreground else colors.error,
                    amountTag = "bank-sync-report-failed",
                    alignEnd = true,
                )
            }
        }
        if (ui != null && names.isEmpty() && !ui.running) {
            item(key = "none") { MetroText(BankSyncCopy.NONE_STARTED, Metro.typography.body, color = colors.secondary) }
        }
        // A bank whose sign-in lapsed comes first, once for all its accounts: it is the one fix the person must make.
        if (reconnects.isNotEmpty()) {
            item(key = "reconnect") { ReportHeading(BankReconnectCopy.HEADING) }
            reconnects.forEachIndexed { i, reconnect ->
                item(key = "reconnect-${reconnect.bank}") {
                    ReconnectLine(reconnect, ledgerBanded(i), onOpen = { onReconnect(reconnect) }, onSyncAgain = onSyncAgain)
                }
            }
        }
        // The accounts a reconnect covers are named there, so this list keeps only the rest.
        val others = failed.filter { it !in waiting }
        if (others.isNotEmpty()) {
            item(key = "failed") { ReportHeading(BankSyncCopy.FAILED_HEADING) }
            others.forEachIndexed { i, name ->
                val failure = failures.getValue(name)
                item(key = "failed-$name") {
                    ReportLine(
                        name,
                        failure.message,
                        ledgerBanded(i),
                        error = true,
                        fix = BankSyncCopy.fix(failure.fix),
                        onFix = { onFix(failure) },
                        onSimpleFin = { onSimpleFin(failure) }.takeIf { BankSyncCopy.atSimpleFin(failure) },
                        onUnlink = { onUnlink(failure) }.takeIf { failure.accountId.isNotEmpty() },
                    )
                }
            }
        }
        if (fetching != null) {
            item(key = "now") { ReportHeading(BankSyncCopy.SYNCING_HEADING) }
            item(key = "now-$fetching") { ReportLine(fetching, BankSyncCopy.WAITING, banded = false) }
        }
        if (synced.isNotEmpty()) {
            item(key = "synced") { ReportHeading(BankSyncCopy.SYNCED) }
            synced.forEachIndexed { i, name ->
                item(key = "synced-$name") { ReportLine(name, null, ledgerBanded(i)) }
            }
        }
        item(key = "end") { Spacer(Modifier.height(MetroDimens.Grid)) }
    }
}

/** A bank to sign in to again at SimpleFIN Bridge: which one, the accounts it stopped, how, and the two buttons. */
@Composable
private fun ReconnectLine(
    reconnect: BankReconnect,
    banded: Boolean,
    onOpen: () -> Unit,
    onSyncAgain: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .ledgerFill(if (banded) ledgerBand else Color.Transparent)
            .padding(vertical = 6.dp)
            .testTag("bank-sync-reconnect-${reconnect.bank}"),
    ) {
        MetroText(BankReconnectCopy.title(reconnect.bank), Metro.typography.body, maxLines = 2)
        MetroText(BankReconnectCopy.stopped(reconnect), Metro.typography.caption, color = Metro.colors.error, maxLines = 3)
        MetroText(BankReconnectCopy.HOW, Metro.typography.caption, color = Metro.colors.secondary, maxLines = 3)
        MetroButtonGrid(Modifier.padding(top = 8.dp, bottom = 4.dp)) {
            MetroButton(BankReconnectCopy.OPEN_BRIDGE, Modifier.testTag("bank-sync-reconnect-open-${reconnect.bank}"), onClick = onOpen)
            MetroButton(BankReconnectCopy.SYNC_AGAIN, Modifier.testTag("bank-sync-reconnect-sync-${reconnect.bank}"), onClick = onSyncAgain)
        }
    }
}

@Composable
private fun ReportHeading(label: String) {
    MetroText(label, Metro.typography.caption, Modifier.padding(top = 14.dp, bottom = 4.dp), color = Metro.accent.text)
}

/** An account on a ledger line: its name, why it failed under it, and the buttons that mend it (at SimpleFIN, then in the app) or unlink it. */
@Composable
private fun ReportLine(
    name: String,
    detail: String?,
    banded: Boolean,
    error: Boolean = false,
    fix: String? = null,
    onFix: () -> Unit = {},
    onSimpleFin: (() -> Unit)? = null,
    onUnlink: (() -> Unit)? = null,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(min = MetroDimens.TouchTarget)
            .ledgerFill(if (banded) ledgerBand else Color.Transparent)
            .padding(vertical = 6.dp)
            .testTag("bank-sync-report-$name"),
        verticalArrangement = Arrangement.Center,
    ) {
        MetroText(name, Metro.typography.body, maxLines = 2)
        if (detail != null) {
            MetroText(detail, Metro.typography.caption, color = if (error) Metro.colors.error else Metro.colors.secondary, maxLines = 2)
        }
        if (onSimpleFin != null || fix != null || onUnlink != null) {
            MetroButtonGrid(Modifier.padding(top = 8.dp, bottom = 4.dp)) {
                if (onSimpleFin != null) {
                    MetroButton(BankSyncCopy.FIX_SIMPLEFIN, Modifier.testTag("bank-sync-simplefin-$name"), onClick = onSimpleFin)
                }
                if (fix != null) MetroButton(fix, Modifier.testTag("bank-sync-fix-$name"), onClick = onFix)
                if (onUnlink != null) MetroButton(BankSyncCopy.UNLINK, Modifier.testTag("bank-sync-unlink-$name"), onClick = onUnlink)
            }
        }
    }
}

/** The question before a failed account's unlink: its bank link goes, the account and its transactions stay. */
@Composable
fun BankSyncUnlinkScreen(
    failure: BankSyncFailure,
    onYes: () -> Unit,
    onKeep: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ConfirmPage(
        title = BankSyncCopy.unlinkTitle(failure.accountName),
        caption = failure.message,
        body = BankLinkCopy.REMOVE_BODY,
        yes = BankSyncCopy.UNLINK,
        onYes = onYes,
        onKeep = onKeep,
        tag = "bank-sync-unlink-confirm",
        modifier = modifier,
    )
}
