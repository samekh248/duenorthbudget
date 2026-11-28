package app.duenorth.budget.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate

class AssistantTest {
    @Test
    fun aBankTransactionAndItsEntryAreADuplicateThatMatches() {
        db { session ->
            entered(session, "mine", date = 20261014)
            bank(session, "bank", date = 20261015)
            val finding = read(session).findings.single()
            assertEquals(FindingKind.DUPLICATE, finding.kind)
            assertEquals("match:bank|mine", finding.key)
            assertEquals(listOf(AssistantCopy.BANK_SYNC, AssistantCopy.ENTERED), finding.sides.map { it.source })
            assertEquals(FindingAction.Match("bank", "mine"), finding.actions.first())
        }
    }

    @Test
    fun aSyncAndAFileImportOfOnePurchaseAreASureDuplicateKeepingTheSync() {
        db { session ->
            bank(session, "import", date = 20261013, financialId = null)
            bank(session, "sync", date = 20261012)
            val finding = read(session).findings.single()
            assertEquals(FindingKind.DUPLICATE, finding.kind)
            assertEquals(FindingSure.HIGH, finding.sure)
            assertEquals(listOf("sync", "import"), finding.sides.map { it.side.id })
            assertEquals(FindingAction.Merge(listOf("sync", "import")), finding.actions.first())
        }
    }

    @Test
    fun twoSyncedCopiesUnderOnePayeeAreOnlyMaybe() {
        db { session ->
            bank(session, "a", date = 20261012, financialId = "f-a")
            bank(session, "b", date = 20261014, financialId = "f-b")
            assertEquals(FindingSure.MAYBE, read(session).findings.single().sure)
        }
    }

    @Test
    fun theSameEntryTwiceIsADuplicateButOtherPayeesAndFarDatesAreNot() {
        db { session ->
            entered(session, "one", date = 20261001, account = "checking")
            entered(session, "two", date = 20261001, account = "checking")
            entered(session, "far", date = 20260920, account = "checking")
            entered(session, "other", date = 20261001, account = "checking", payee = "p-gas")
            val finding = read(session).findings.single()
            assertEquals(FindingSure.HIGH, finding.sure)
            assertEquals(setOf("one", "two"), finding.sides.map { it.side.id }.toSet())
        }
    }

    @Test
    fun anEntryWithItsBankCopyInAnotherAccountIsInTheWrongAccount() {
        db { session ->
            // Checking hears from the bank, so an entry there should have met its bank copy.
            bank(session, "paycheck", date = 20261001, account = "checking", amount = 250000, financialId = "f-pay")
            entered(session, "gas", date = 20261012, account = "checking", amount = -5420, category = "c-dining")
            bank(session, "visa-gas", date = 20261013, account = "visa", amount = -5420, financialId = "f-gas")
            val finding = read(session).findings.single()
            assertEquals(FindingKind.WRONG_ACCOUNT, finding.kind)
            assertEquals(FindingSure.HIGH, finding.sure)
            assertEquals("You entered this in Checking, but the bank shows the same charge in Visa.", finding.headline)
            assertEquals(FindingAction.MoveAndMatch("gas", "visa-gas"), finding.actions.first())
        }
    }

    @Test
    fun moveAndMatchLeavesTheBankCopyWithTheEntrysDetails() {
        db { session ->
            entered(session, "gas", date = 20261012, account = "checking", amount = -5420, category = "c-dining", note = "road trip")
            bank(session, "visa-gas", date = 20261013, account = "visa", amount = -5420, financialId = "f-gas")
            assertEquals(WriteResult.Saved, AssistantBook(session, TODAY).moveAndMatch("gas", "visa-gas"))
            val alive = session.query("SELECT id FROM transactions WHERE IFNULL(tombstone, 0) = 0").map { it.str("id") }
            assertEquals(listOf("visa-gas"), alive)
            val row = session.query("SELECT * FROM transactions WHERE id = 'visa-gas'").single()
            assertEquals("visa", row.str("acct"))
            assertEquals("c-dining", row.str("category"))
            assertEquals("p-corner", row.str("description"))
            assertTrue(row.str("notes")!!.startsWith("road trip\nMatched 10/31 from Checking: bank CORNER COFFEE #42"))
            assertTrue(read(session).findings.isEmpty())
        }
    }

    @Test
    fun moveAndMatchIntoAnOffBudgetAccountDropsTheCategory() {
        db { session ->
            session.exec("INSERT INTO accounts (id, name, offbudget, type, sort_order) VALUES ('loan', 'Loan', 1, 'other', 2)")
            entered(session, "pay", date = 20261012, account = "checking", amount = -9000, category = "c-dining")
            bank(session, "loan-pay", date = 20261012, account = "loan", amount = -9000, financialId = "f-loan")
            AssistantBook(session, TODAY).moveAndMatch("pay", "loan-pay")
            assertNull(session.query("SELECT category FROM transactions WHERE id = 'loan-pay'").single().str("category"))
        }
    }

    @Test
    fun anOldEntryTheBankNeverSentIsFlagged() {
        db { session ->
            bank(session, "paycheck", date = 20261001, account = "checking", amount = 250000, financialId = "f-pay")
            entered(session, "refund", date = 20261015, account = "checking", amount = 1999)
            entered(session, "recent", date = 20261028, account = "checking", amount = 777)
            entered(session, "cash", date = 20261001, account = "wallet", amount = -500)
            val finding = read(session).findings.single()
            assertEquals(FindingKind.NO_BANK_MATCH, finding.kind)
            assertEquals(
                "refund",
                finding.sides
                    .single()
                    .side.id,
            )
            assertEquals(listOf("16 days old", AssistantCopy.NOTHING_FROM_BANK), finding.reasons)
            assertEquals(FindingAction.Open("checking", "refund"), finding.actions.first())
        }
    }

    @Test
    fun aDismissedFindingStaysAwayAndAMatchDismissalIsTheInboxsNotAMatch() {
        db { session ->
            bank(session, "paycheck", date = 20261001, account = "checking", amount = 250000, financialId = "f-pay")
            entered(session, "refund", date = 20261015, account = "checking", amount = 1999)
            val key = read(session).findings.single().key
            AssistantBook(session, TODAY).dismiss(key)
            assertTrue(read(session).findings.isEmpty())
            assertEquals(setOf("nobank:refund"), AssistantBook.dismissed(session))
            assertEquals("bank" to "mine", AssistantBook.matchIds("match:bank|mine"))
            assertNull(AssistantBook.matchIds(key))
        }
    }

    @Test
    fun eachTransactionSitsInOneFinding() {
        db { session ->
            entered(session, "mine", date = 20261014)
            bank(session, "bank", date = 20261015)
            bank(session, "bank-copy", date = 20261015, financialId = null)
            val findings = read(session).findings
            val ids = findings.flatMap { f -> f.sides.map { it.side.id } }
            // The entry matches one bank copy; the other waits for that to settle.
            assertEquals(ids.size, ids.toSet().size)
            assertEquals(1, findings.size)
        }
    }

    @Test
    fun anEntryOffByATipFromItsBankCopyTakesTheBankAmount() {
        db { session ->
            entered(session, "dinner", date = 20261020, amount = -4000, category = "c-dining")
            bank(session, "bank-dinner", date = 20261022, amount = -4720, financialId = "f-d")
            session.exec("UPDATE transactions SET description = 'p-corner' WHERE id = 'bank-dinner'")
            val finding = read(session).findings.single()
            assertEquals(FindingKind.NEAR_DUPLICATE, finding.kind)
            assertEquals(-720L, finding.difference)
            assertEquals(WriteResult.Saved, AssistantBook(session, TODAY).adoptAndMatch("dinner", "bank-dinner"))
            val row = session.query("SELECT * FROM transactions WHERE id = 'bank-dinner'").single()
            assertEquals(-4720L, row.long("amount"))
            assertEquals("c-dining", row.str("category"))
            assertEquals(1, session.query("SELECT id FROM transactions WHERE IFNULL(tombstone, 0) = 0").size)
        }
    }

    @Test
    fun moneyOutOfOneAccountAndIntoAnotherLinksAsATransfer() {
        db { session ->
            bank(session, "out", date = 20261020, account = "checking", amount = -50000, financialId = "f-out")
            bank(session, "in", date = 20261021, account = "visa", amount = 50000, financialId = "f-in")
            session.exec("UPDATE transactions SET category = 'c-dining' WHERE id = 'out'")
            val finding = read(session).findings.single()
            assertEquals(FindingKind.TRANSFER, finding.kind)
            assertEquals(FindingSure.HIGH, finding.sure)
            assertEquals(
                WriteResult.Saved,
                AssistantBook(
                    session,
                    TODAY,
                    generateSequence(1) {
                        it + 1
                    }.map { "p-new-$it" }.iterator()::next,
                ).linkTransfer("out", "in"),
            )
            val out = session.query("SELECT * FROM transactions WHERE id = 'out'").single()
            val into = session.query("SELECT * FROM transactions WHERE id = 'in'").single()
            assertEquals("in", out.str("transferred_id"))
            assertEquals("out", into.str("transferred_id"))
            assertNull(out.str("category"))
            assertEquals(
                "visa",
                session
                    .query(
                        "SELECT transfer_acct FROM payees WHERE id = ?",
                        listOf(out.str("description")),
                    ).single()
                    .str("transfer_acct"),
            )
            assertTrue(read(session).findings.isEmpty())
        }
    }

    @Test
    fun anEntryWhosePayeeIsAlmostAlwaysElsewhereMayBeInTheWrongAccount() {
        db { session ->
            (1..6).forEach { bank(session, "gas-$it", date = 20260900 + it, amount = -3000L - it, payee = "p-gas", financialId = "f-g$it") }
            entered(session, "gas-cash", date = 20261025, account = "wallet", amount = -2500, payee = "p-gas", category = "c-dining")
            val finding = read(session).findings.single()
            assertEquals(FindingKind.WRONG_ACCOUNT, finding.kind)
            assertEquals(FindingSure.MAYBE, finding.sure)
            assertEquals(FindingAction.MoveTo("gas-cash", "visa", "Visa"), finding.actions.first())
            assertEquals(WriteResult.Saved, AssistantBook(session, TODAY).moveTo("gas-cash", "visa"))
            assertEquals("visa", session.query("SELECT acct FROM transactions WHERE id = 'gas-cash'").single().str("acct"))
        }
    }

    @Test
    fun accountsThatHaveGoneQuietOrUnreconciledAreFlagged() {
        db { session ->
            val fiveDaysAgo =
                TODAY
                    .minusDays(5)
                    .atStartOfDay(java.time.ZoneId.systemDefault())
                    .toInstant()
                    .toEpochMilli()
            session.exec(
                "UPDATE accounts SET account_sync_source = 'simpleFin', account_id = 'b-1', last_sync = ? WHERE id = 'visa'",
                listOf(fiveDaysAgo.toString()),
            )
            bank(session, "old", date = 20260801, account = "checking", amount = -100, financialId = "f-old")
            session.exec("UPDATE transactions SET reconciled = 1 WHERE id = 'old'")
            bank(session, "new", date = 20261020, account = "checking", amount = -200, financialId = "f-new")
            bank(session, "stuck", date = 20260920, account = "visa", amount = -300, financialId = "f-stuck")
            session.exec("UPDATE transactions SET cleared = 0 WHERE id = 'stuck'")
            val kinds = read(session).findings.map { it.kind to it.accountId }
            assertEquals(
                listOf(
                    FindingKind.STALE_SYNC to "visa",
                    FindingKind.RECONCILE to "checking",
                    FindingKind.OLD_UNCLEARED to "visa",
                ),
                kinds,
            )
            AssistantBook(session, TODAY).dismiss(read(session).findings.first().key)
            AssistantBook(session, TODAY).dismiss(read(session).findings.first().key)
            // An account finding's key survives the next dismissal's clean-up.
            assertEquals(2, AssistantBook.dismissed(session).size)
        }
    }

    @Test
    fun anOverspentCategoryAndOverbudgetingShowInEnvelopeMode() {
        db { session ->
            entered(session, "dinner", date = 20261012, account = "checking", amount = -5420, category = "c-dining")
            val budget = readAll(session).findings.filter { it.kind.group == FindingGroup.BUDGET }
            val overspent = budget.single()
            assertEquals(FindingKind.OVERSPENT, overspent.kind)
            assertEquals(FindingAction.CoverCategory("c-dining"), overspent.actions.first())
            assertEquals(FindingFigure(AssistantCopy.AVAILABLE, -5420), overspent.figures.last())
            assertEquals("overspent:202610|c-dining|-5420", overspent.key)

            // Covered, but with money the month does not have: to budget goes below zero.
            session.exec("INSERT INTO zero_budgets (id, month, category, amount) VALUES ('202610-c-dining', 202610, 'c-dining', 6000)")
            val after = readAll(session).findings.filter { it.kind.group == FindingGroup.BUDGET }
            assertEquals(listOf(FindingKind.TO_BUDGET), after.map { it.kind })
            assertEquals("You've budgeted more in October than you have.", after.single().headline)
            assertEquals(FindingFigure(AssistantCopy.TO_BUDGET, -6000), after.single().figures.single())

            session.exec("UPDATE preferences SET value = 'tracking' WHERE id = 'budgetType'")
            assertTrue(readAll(session).findings.none { it.kind.group == FindingGroup.BUDGET && it.kind != FindingKind.BILLS_AHEAD })
        }
    }

    @Test
    fun aCategoryUnderItsGoalIsBelowGoal() {
        db { session ->
            session.exec("INSERT INTO category_groups (id, name, is_income, sort_order) VALUES ('g-in', 'Income', 1, 1)")
            session.exec("INSERT INTO categories (id, name, is_income, cat_group) VALUES ('c-pay', 'Pay', 1, 'g-in')")
            insert(session, "pay", 20261001, 50000, "checking", "p-bank", "c-pay", null, "f-pay", "ACME PAYROLL")
            session.exec(
                "INSERT INTO zero_budgets (id, month, category, amount, goal) VALUES ('202610-c-dining', 202610, 'c-dining', 10000, 20000)",
            )
            val below = readAll(session).findings.filter { it.kind.group == FindingGroup.BUDGET }
            assertEquals(listOf(FindingKind.UNDERFUNDED, FindingKind.TO_BUDGET), below.map { it.kind })
            assertEquals(listOf(FindingFigure(AssistantCopy.BUDGETED, 10000), FindingFigure(AssistantCopy.GOAL, 20000)), below[0].figures)
            assertEquals(FindingAction.HoldForNext, below[1].actions.first())
        }
    }

    @Test
    fun billsDueBeforeTheMoneyIsThereAreBillsAhead() {
        db { session ->
            session.exec("UPDATE preferences SET value = 'tracking' WHERE id = 'budgetType'")
            insert(session, "pay", 20261001, 20000, "checking", "p-bank", null, null, "f-pay", "ACME PAYROLL")
            insert(session, "rent", 20261005, -15000, "checking", "p-gas", null, null, "f-rent", "RENT")
            val made = SchedulesBook(session, { TODAY }).createFromTransaction("rent", "monthly", "2026-11-05")
            assertTrue(made.toString(), made !is ScheduleWriteResult.Rejected)
            val bills = readAll(session).findings.single { it.kind == FindingKind.BILLS_AHEAD }
            assertEquals("checking", bills.accountId)
            assertEquals("bills:20261105|checking|-10000", bills.key)
            assertEquals(
                listOf(
                    FindingFigure(AssistantCopy.BALANCE_NOW, 5000),
                    FindingFigure(AssistantCopy.dueIn(BudgetChecks.BILLS_DAYS), -15000),
                    FindingFigure(AssistantCopy.LOWEST, -10000),
                ),
                bills.figures,
            )
            // A day dismissed once it has gone by is forgotten at the next dismissal.
            AssistantBook(session, TODAY).dismiss(bills.key)
            AssistantBook(session, LocalDate.of(2026, 11, 6)).dismiss("other:x")
            assertEquals(setOf("other:x"), AssistantBook.dismissed(session))
        }
    }

    @Test
    fun aBankBalanceThatIsNotTheRegistersIsAMismatch() {
        db { session ->
            val now = TODAY.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            session.exec(
                """
                UPDATE accounts SET account_sync_source = 'simpleFin', account_id = 'b-1', last_sync = ?, balance_current = 5000
                WHERE id = 'checking'
                """.trimIndent(),
                listOf(now.toString()),
            )
            bank(session, "pay", date = 20261020, account = "checking", amount = 4000, financialId = "f-pay")
            val mismatch = read(session).findings.single()
            assertEquals(FindingKind.BANK_BALANCE, mismatch.kind)
            assertEquals(1000L, mismatch.difference)
            assertEquals(FindingAction.Reconcile("checking"), mismatch.actions.first())
            session.exec("UPDATE accounts SET balance_current = 4000 WHERE id = 'checking'")
            assertTrue(read(session).findings.isEmpty())
        }
    }

    @Test
    fun aGapTheSizeOfTheBankMinimumIsNotAMismatch() {
        db { session ->
            val now = TODAY.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            session.exec(
                """
                UPDATE accounts SET account_sync_source = 'simpleFin', account_id = 'b-1', last_sync = ?, balance_current = 3500
                WHERE id = 'checking'
                """.trimIndent(),
                listOf(now.toString()),
            )
            bank(session, "pay", date = 20261020, account = "checking", amount = 4000, financialId = "f-pay")
            // The bank leaves its $5 out of the balance it reports.
            assertEquals(500L, read(session).findings.single().let { -it.difference!! })
            val book = AccountsBook(session, TODAY)
            assertEquals(AccountWriteResult.Saved("checking"), book.setBankMinimum("checking", 500))
            assertEquals(500L, book.detail("checking")!!.bankMinimumMinor)
            assertTrue(read(session).findings.isEmpty())
            // The register never heard of the $5 the bank holds.
            session.exec("UPDATE accounts SET balance_current = 4500 WHERE id = 'checking'")
            assertTrue(read(session).findings.isEmpty())
            // Any other gap is still a mismatch.
            session.exec("UPDATE accounts SET balance_current = 4600 WHERE id = 'checking'")
            assertEquals(FindingKind.BANK_BALANCE, read(session).findings.single().kind)
            assertEquals(AccountWriteResult.Rejected(AccountsCopy.NOT_NEGATIVE), book.setBankMinimum("checking", -1))
            book.setBankMinimum("checking", 0)
            session.exec("UPDATE accounts SET balance_current = 4500 WHERE id = 'checking'")
            assertEquals(FindingKind.BANK_BALANCE, read(session).findings.single().kind)
        }
    }

    @Test
    fun aBankWhoseSignInLapsedAsksOnceForEveryAccountItStopped() {
        db { session ->
            session.exec("INSERT INTO banks (id, bank_id, name, tombstone) VALUES ('bank-chase', 'chase.com', 'Chase', 0)")
            session.exec(
                "UPDATE accounts SET account_sync_source = 'simpleFin', account_id = 'sf-' || id, bank = 'bank-chase' WHERE id IN ('visa', 'checking')",
            )
            val transport =
                object : BankSyncTransport {
                    override fun fetchTransactions(
                        serverAddress: String,
                        token: String,
                        bankAccountId: String,
                        startDateIso: String,
                    ): List<ParsedImportRow> = throw SimpleFinError.of("ACCOUNT_NEEDS_ATTENTION")
                }
            val summary =
                BankSyncBook(session, transport).syncAll("https://example.test", "token", TODAY, 1L, {
                    java.util.UUID
                        .randomUUID()
                        .toString()
                })
            assertEquals(listOf("Chase", "Chase"), summary.failures.map { it.bankName })
            // The failures are kept where a sync leaves them; the assistant reads them from there.
            SyncSchema.putState(session, BankSyncFailure.STATE_KEY, BankSyncFailure.encode(summary.failures))
            val findings = read(session).findings.filter { it.kind.group == FindingGroup.ACCOUNTS }
            val reconnect = findings.single { it.kind == FindingKind.RECONNECT_BANK }
            assertEquals(listOf(FindingAction.OpenSimpleFin, FindingAction.SyncBank), reconnect.actions.take(2))
            assertTrue(reconnect.headline, reconnect.headline.startsWith("Chase wants you to sign in again"))
            assertTrue(reconnect.headline, "Visa" in reconnect.headline && "Checking" in reconnect.headline)
            // The reconnect says why they are stale, so they are not flagged stale as well.
            assertTrue(findings.none { it.kind == FindingKind.STALE_SYNC })
            // A clean sync (or a dismissed failure) clears the kept failures, and the reconnect with them.
            SyncSchema.putState(session, BankSyncFailure.STATE_KEY, BankSyncFailure.encode(emptyList()))
            assertTrue(read(session).findings.none { it.kind == FindingKind.RECONNECT_BANK })
        }
    }

    @Test
    fun reconnectsGroupByBankAndKeepTheirOrder() {
        val failures =
            listOf(
                BankSyncFailure("Card", SimpleFinError.NEEDS_ATTENTION, "card", BankSyncFix.SIMPLEFIN, "Chase"),
                BankSyncFailure("Savings", SimpleFinError.ACCOUNT_MISSING, "savings", BankSyncFix.RELINK, "Ally"),
                BankSyncFailure("Loan", SimpleFinError.NEEDS_ATTENTION, "loan", BankSyncFix.SIMPLEFIN),
                BankSyncFailure("Checking", SimpleFinError.NEEDS_ATTENTION, "checking", BankSyncFix.SIMPLEFIN, "Chase"),
            )
        val reconnects = BankReconnect.of(failures)
        assertEquals(listOf("Chase", "Loan"), reconnects.map { it.bank })
        assertEquals(listOf("Card", "Checking"), reconnects.first().accountNames)
        assertEquals("reconnect 2 banks", BankReconnectCopy.titleOf(reconnects))
        assertEquals("Card and Checking stopped syncing", BankReconnectCopy.stopped(reconnects.first()))
        assertEquals("2 accounts stopped syncing", BankReconnectCopy.stoppedShort(reconnects.first()))
        // Failures kept by an older app, with no bank name, still read.
        assertEquals("", BankSyncFailure.decode("[{\"accountName\":\"Card\",\"message\":\"x\"}]").single().bankName)
    }

    @Test
    fun bankSyncKeepsTheBanksBalance() {
        db { session ->
            session.exec("UPDATE accounts SET account_sync_source = 'simpleFin', account_id = 'b-1' WHERE id = 'checking'")
            val transport =
                object : BankSyncTransport {
                    override fun fetchTransactions(
                        serverAddress: String,
                        token: String,
                        bankAccountId: String,
                        startDateIso: String,
                    ): List<ParsedImportRow> = emptyList()

                    override fun fetchAccount(
                        serverAddress: String,
                        token: String,
                        bankAccountId: String,
                        startDateIso: String,
                    ) = BankFetch(listOf(ParsedImportRow(20261020, "Pay", 4000, financialId = "n1")), 12345)
                }
            BankSyncBook(session, transport).syncAll("https://example.test", "token", TODAY, 1L, {
                java.util.UUID
                    .randomUUID()
                    .toString()
            })
            assertEquals(
                12345L,
                session.query("SELECT balance_current FROM accounts WHERE id = 'checking'").single().long("balance_current"),
            )
        }
    }

    @Test
    fun aMonthlyPaymentWithNoScheduleCanBecomeOne() {
        db { session ->
            listOf(20260701, 20260801, 20260901, 20261001).forEach { date ->
                insert(session, "gym-$date", date, -4999, "checking", "p-gas", null, null, "f-$date", "GYM")
            }
            val finding = readAll(session).findings.single { it.kind == FindingKind.RECURRING }
            assertEquals(FindingSure.HIGH, finding.sure)
            assertEquals(FindingAction.MakeSchedule("gym-20261001", "2026-11-01"), finding.actions.first())
            val made = SchedulesBook(session, { TODAY }).createFromTransaction("gym-20261001", "monthly", "2026-11-01")
            assertEquals(ScheduleWriteResult.Posted, made)
            assertTrue(readAll(session).findings.none { it.kind == FindingKind.RECURRING })
        }
    }

    @Test
    fun aScheduleWhoseDayWentByIsMissedAndAPriceChangeIsSeen() {
        db { session ->
            insert(session, "rent", 20260920, -150000, "checking", "p-gas", null, null, "f-rent", "RENT")
            val book = SchedulesBook(session, { TODAY })
            assertEquals(ScheduleWriteResult.Posted, book.createFromTransaction("rent", "monthly", "2026-10-20"))
            val scheduleId = book.listAll().single().id
            val missed = readAll(session).findings.single { it.kind == FindingKind.MISSED_SCHEDULE }
            assertEquals(FindingAction.PostSchedule(scheduleId), missed.actions.first())
            assertEquals(ScheduleWriteResult.Skipped, book.skip(scheduleId))
            assertTrue(readAll(session).findings.none { it.kind == FindingKind.MISSED_SCHEDULE })

            insert(session, "rent-a", 20260920, -155000, "checking", "p-gas", null, null, "f-a", "RENT")
            insert(session, "rent-b", 20261020, -155000, "checking", "p-gas", null, null, "f-b", "RENT")
            session.exec("UPDATE transactions SET schedule = ? WHERE id IN ('rent-a', 'rent-b')", listOf(scheduleId))
            val price = readAll(session).findings.single { it.kind == FindingKind.PRICE_CHANGE }
            assertEquals(FindingAction.UpdateScheduleAmount(scheduleId, -155000), price.actions.first())
            assertEquals(-5000L, price.difference)
            assertEquals(ScheduleWriteResult.Posted, book.save(book.draft(scheduleId)!!.copy(amountMinor = -155000)))
            assertTrue(readAll(session).findings.none { it.kind == FindingKind.PRICE_CHANGE })
        }
    }

    @Test
    fun postingAMissedScheduleEntersItAndClearsTheFinding() {
        db { session ->
            insert(session, "rent", 20260920, -150000, "checking", "p-gas", null, null, "f-rent", "RENT")
            val book = SchedulesBook(session, { TODAY })
            assertEquals(ScheduleWriteResult.Posted, book.createFromTransaction("rent", "monthly", "2026-10-20"))
            val scheduleId = book.listAll().single().id
            assertTrue(readAll(session).findings.any { it.kind == FindingKind.MISSED_SCHEDULE })
            assertEquals(ScheduleWriteResult.Posted, book.post(scheduleId))
            assertTrue(readAll(session).findings.none { it.kind == FindingKind.MISSED_SCHEDULE })
            val posted = session.query("SELECT schedule FROM transactions WHERE date = 20261020").single()
            assertEquals(scheduleId, posted.str("schedule"))
        }
    }

    @Test
    fun postingAMissedCardPaymentEntersATransfer() {
        db { session ->
            // Actual's transfer payees have no name: the account they pay into names them.
            session.exec("INSERT INTO payees (id, name, transfer_acct) VALUES ('p-to-visa', '', 'visa')")
            insert(session, "pay", 20260920, -40000, "checking", "p-to-visa", null, null, null, null)
            val book = SchedulesBook(session, { TODAY })
            assertEquals(ScheduleWriteResult.Posted, book.createFromTransaction("pay", "monthly", "2026-10-20"))
            val scheduleId = book.listAll().single().id
            assertTrue(readAll(session).findings.any { it.kind == FindingKind.MISSED_SCHEDULE })
            assertEquals(ScheduleWriteResult.Posted, book.post(scheduleId))
            assertTrue(readAll(session).findings.none { it.kind == FindingKind.MISSED_SCHEDULE })
            val rows =
                session
                    .query("SELECT acct, amount, schedule, transferred_id FROM transactions WHERE date = 20261020 ORDER BY amount")
                    .map { Triple(it.str("acct"), it.long("amount"), it.str("transferred_id") != null) }
            assertEquals(listOf(Triple("checking", -40000L, true), Triple("visa", 40000L, true)), rows)
        }
    }

    @Test
    fun aPayeeAlwaysInOneCategoryGetsARuleIdea() {
        db { session ->
            (1..4).forEach { insert(session, "gas-$it", 20261000 + it, -3000, "checking", "p-gas", "c-dining", null, "f-$it", "SHELL") }
            val idea = readAll(session).findings.single { it.kind == FindingKind.RULE_IDEA }
            assertEquals("Shell went to Dining all 4 times. A rule could do it for you.", idea.headline)
            assertEquals(FindingAction.MakeRule("p-gas", "c-dining"), idea.actions.first())
            RulesBook(session).insertPayeeCategoryRule("p-gas", "c-dining")
            assertTrue(readAll(session).findings.none { it.kind == FindingKind.RULE_IDEA })
        }
    }

    @Test
    fun oneShopUnderTwoNamesIsALookAlike() {
        assertEquals("costco", TidyChecks.tidy("COSTCO #1123"))
        assertEquals("costco", TidyChecks.tidy("Costco."))
        db { session ->
            entered(session, "mine", date = 20260901)
            entered(session, "mine-2", date = 20260905)
            bank(session, "bank", date = 20261015)
            val alike = readAll(session).findings.single { it.kind == FindingKind.LOOKALIKE_PAYEE }
            assertEquals(FindingAction.MergePayees("p-bank", "Corner Coffee"), alike.actions.first())
            val merged = PayeeBook(session).rename("p-bank", "Corner Coffee", confirmMerge = true, rememberRule = true)
            assertEquals(PayeeWriteResult.Saved, merged)
            assertTrue(readAll(session).findings.none { it.kind == FindingKind.LOOKALIKE_PAYEE })
        }
    }

    /** The transaction and account checks; the budget, schedule and tidy-up checks have tests of their own. */
    private fun read(session: SqlSession) =
        AssistantReport(
            readAll(session).findings.filter { it.kind.group == FindingGroup.TRANSACTIONS || it.kind.group == FindingGroup.ACCOUNTS },
        )

    private fun readAll(session: SqlSession) = AssistantReader.read(session, TODAY)

    private fun entered(
        session: SqlSession,
        id: String,
        date: Int,
        amount: Long = -575,
        account: String = "visa",
        category: String? = null,
        note: String? = null,
        payee: String = "p-corner",
    ) = insert(session, id, date, amount, account, payee, category, note, null, null)

    private fun bank(
        session: SqlSession,
        id: String,
        date: Int,
        financialId: String? = "f-1",
        account: String = "visa",
        amount: Long = -575,
        payee: String = "p-bank",
    ) = insert(session, id, date, amount, account, payee, null, null, financialId, "CORNER COFFEE #42")

    private fun insert(
        session: SqlSession,
        id: String,
        date: Int,
        amount: Long,
        account: String,
        payee: String,
        category: String?,
        note: String?,
        financialId: String?,
        imported: String?,
    ) {
        session.exec(
            """
            INSERT INTO transactions (id, acct, amount, description, notes, date, category, financial_id, imported_description, sort_order)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            listOf(id, account, amount, payee, note, date, category, financialId, imported, date.toDouble()),
        )
    }

    private fun db(block: (SqlSession) -> Unit) {
        val file = File.createTempFile("assistant", ".sqlite")
        file.delete()
        try {
            JdbcSessionOpener().use(file) { session ->
                ActualSchema.create(session)
                session.exec("INSERT OR REPLACE INTO preferences (id, value) VALUES ('budgetType', 'envelope')")
                session.exec("INSERT OR REPLACE INTO preferences (id, value) VALUES ('currency', 'USD')")
                session.exec("INSERT INTO category_groups (id, name, is_income, sort_order) VALUES ('g-fun', 'Fun', 0, 0)")
                session.exec("INSERT INTO categories (id, name, is_income, cat_group) VALUES ('c-dining', 'Dining', 0, 'g-fun')")
                session.exec("INSERT INTO accounts (id, name, offbudget, type, sort_order) VALUES ('visa', 'Visa', 0, 'credit', 0)")
                session.exec(
                    "INSERT INTO accounts (id, name, offbudget, type, sort_order) VALUES ('checking', 'Checking', 0, 'checking', 1)",
                )
                session.exec("INSERT INTO accounts (id, name, offbudget, type, sort_order) VALUES ('wallet', 'Wallet', 0, 'cash', 2)")
                session.exec("INSERT INTO payees (id, name) VALUES ('p-corner', 'Corner Coffee')")
                session.exec("INSERT INTO payees (id, name) VALUES ('p-bank', 'CORNER COFFEE #42')")
                session.exec("INSERT INTO payees (id, name) VALUES ('p-gas', 'Shell')")
                block(session)
            }
        } finally {
            file.delete()
        }
    }

    private companion object {
        val TODAY: LocalDate = LocalDate.of(2026, 10, 31)
    }
}
