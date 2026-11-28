package app.duenorth.budget

import app.duenorth.budget.core.BankSyncFailure
import app.duenorth.budget.core.BankSyncFix
import app.duenorth.budget.core.SimpleFinError

/** A bank sync where Chase's sign-in at SimpleFIN lapsed, stopping two accounts, and Ally lost one. */
internal fun reconnectSample() =
    BankSyncUi(
        running = false,
        started = listOf("Everyday checking", "Sapphire card", "Ally savings", "Joint checking"),
        failures =
            listOf(
                BankSyncFailure("Everyday checking", SimpleFinError.NEEDS_ATTENTION, "checking", BankSyncFix.SIMPLEFIN, "Chase"),
                BankSyncFailure("Sapphire card", SimpleFinError.NEEDS_ATTENTION, "card", BankSyncFix.SIMPLEFIN, "Chase"),
                BankSyncFailure("Ally savings", SimpleFinError.ACCOUNT_MISSING, "savings", BankSyncFix.RELINK, "Ally Bank"),
            ),
    )
