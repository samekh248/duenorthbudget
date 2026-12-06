package app.duenorth.budget

import android.os.Looper
import app.duenorth.budget.core.ActualTransport
import app.duenorth.budget.core.BudgetClock
import app.duenorth.budget.core.BudgetLibrary
import app.duenorth.budget.core.KeyMaterial
import app.duenorth.budget.core.MemorySecretStore
import app.duenorth.budget.core.OnboardingCopy
import app.duenorth.budget.core.OnboardingPath
import app.duenorth.budget.core.OnboardingStep
import app.duenorth.budget.core.ProbeHttp
import app.duenorth.budget.core.ProbeResponse
import app.duenorth.budget.core.RemoteFile
import app.duenorth.budget.core.ServerProbe
import app.duenorth.budget.core.SignInMethod
import app.duenorth.budget.core.SyncAuthException
import app.duenorth.budget.core.SyncCoordinator
import app.duenorth.budget.core.SyncCopy
import app.duenorth.budget.core.activeInstance
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class OnboardingFlowTest {
    private val transport = FakeTransport()

    @Test
    fun freshPhoneOpensOnWelcome() {
        val (_, model) = model("fresh")
        assertEquals(ShellRoute.Welcome, model.state.value.route)
        assertNotNull(model.state.value.onboarding)
        assertFalse(model.back())
    }

    @Test
    fun phoneWithABudgetNeverSeesWelcome() {
        val root = root("existing")
        library(root).create("Home", "USD")
        // A leftover progress file from an earlier install is dropped.
        library(root).onboarding().write(
            app.duenorth.budget.core
                .OnboardingProgress(step = OnboardingStep.ADDRESS),
        )
        val model = model(root)
        awaitMain { model.state.value.shell != null }
        assertEquals(ShellRoute.Home, model.state.value.route)
        assertNull(model.state.value.onboarding)
        assertNull(library(root).onboarding().read())
    }

    @Test
    fun phoneOnlyPathCreatesABudgetWithNoServerQuestions() {
        val (library, model) = model("phone")
        model.onboarding.choosePhone()
        assertEquals(ShellRoute.Create, model.state.value.route)
        // Back from the new-budget page returns to welcome.
        assertTrue(model.back())
        assertEquals(ShellRoute.Welcome, model.state.value.route)
        model.onboarding.choosePhone()
        model.budgetFiles.create("", "USD")
        awaitMain { model.state.value.createError != null }
        assertTrue(library.list().isEmpty())
        model.budgetFiles.create("Home", "EUR")
        awaitMain { model.state.value.shell != null }
        assertEquals(
            "Home",
            model.state.value.shell!!
                .budgetName,
        )
        assertNull(model.state.value.onboarding)
        awaitMain { library.onboarding().read() == null }
        assertTrue(transport.logins.isEmpty())
    }

    @Test
    fun sampleFromWelcomeOpensAFilledInBudgetAndEndsSetup() {
        val (library, model) = model("sample")
        model.budgetFiles.trySample()
        awaitMain { model.state.value.shell != null }
        val state = model.state.value
        assertEquals(ShellRoute.Home, state.route)
        assertEquals("Sample budget", state.shell!!.budgetName)
        assertTrue(state.shell!!.inbox.isNotEmpty())
        assertNull(state.onboarding)
        assertEquals(1, library.list().size)
        awaitMain { library.onboarding().read() == null }
        assertTrue(transport.logins.isEmpty())
    }

    @Test
    fun serverPathSignsInNamesTheInstanceAndSendsANewBudget() {
        val (library, model) = model("server")
        model.onboarding.chooseServer()
        assertEquals(ShellRoute.OnboardingAddress, model.state.value.route)
        model.onboarding.setAddress("budget.example.com")
        model.onboarding.check()
        awaitMain { model.state.value.route == ShellRoute.OnboardingSignIn }
        val progress =
            model.state.value.onboarding!!
                .progress
        assertEquals("https://budget.example.com", progress.readyAddress)
        assertEquals(setOf(SignInMethod.PASSWORD), progress.methods)
        assertEquals("budget.example.com", progress.instanceLabel)

        model.onboarding.setLabel("home server")
        model.onboarding.signIn("wrong")
        awaitMain {
            model.state.value.onboarding
                ?.signInError != null
        }
        assertEquals(
            SyncCopy.SIGN_IN_FAILED,
            model.state.value.onboarding!!
                .signInError,
        )
        assertEquals(ShellRoute.OnboardingSignIn, model.state.value.route)

        model.onboarding.signIn(FakeTransport.PASSWORD)
        awaitMain { model.state.value.route == ShellRoute.OnboardingFiles }
        val active = library.settings().activeInstance()!!
        assertEquals("home server", active.label)
        assertEquals("https://budget.example.com", active.address)

        model.onboarding.newBudget()
        assertEquals(ShellRoute.Create, model.state.value.route)
        model.budgetFiles.create("Household", "USD")
        awaitMain { model.state.value.shell != null }
        awaitMain { transport.uploads.isNotEmpty() }
        assertEquals("Household", transport.uploads.single())
        assertNull(model.state.value.onboarding)
    }

    @Test
    fun wrongAddressSaysWhyAndKeepsTheText() {
        val (_, model) = model("wrong", http = { throw IOException("refused") })
        model.onboarding.chooseServer()
        model.onboarding.setAddress("nowhere.example")
        model.onboarding.check()
        awaitMain {
            model.state.value.onboarding
                ?.addressError != null
        }
        val ui = model.state.value.onboarding!!
        assertEquals(OnboardingCopy.NOT_REACHED, ui.addressError)
        assertEquals("nowhere.example", ui.progress.addressText)
        assertEquals(ShellRoute.OnboardingAddress, model.state.value.route)
        model.onboarding.setAddress("")
        model.onboarding.check()
        assertEquals(
            OnboardingCopy.ENTER_ADDRESS,
            model.state.value.onboarding!!
                .addressError,
        )
    }

    @Test
    fun leavingAndComingBackResumesTheSameStep() {
        val root = root("resume")
        val first = model(root)
        first.onboarding.chooseServer()
        first.onboarding.setAddress("budget.example.com")
        first.onboarding.check()
        awaitMain { first.state.value.route == ShellRoute.OnboardingSignIn }
        first.onboarding.setLabel("home")
        awaitMain { library(root).onboarding().read()?.instanceLabel == "home" }
        val saved = File(root, "onboarding.json").readText()
        assertFalse(saved.contains(FakeTransport.PASSWORD))

        // A new view model over the same files is the app after a force stop.
        val second = model(root)
        awaitMain { second.state.value.route == ShellRoute.OnboardingSignIn }
        val progress =
            second.state.value.onboarding!!
                .progress
        assertEquals("budget.example.com", progress.addressText)
        assertEquals("home", progress.instanceLabel)
        assertEquals(OnboardingPath.SERVER, progress.path)

        assertTrue(second.back())
        assertEquals(ShellRoute.OnboardingAddress, second.state.value.route)
        assertEquals(
            "budget.example.com",
            second.state.value.onboarding!!
                .progress.addressText,
        )
        assertTrue(second.back())
        assertEquals(ShellRoute.Welcome, second.state.value.route)
    }

    @Test
    fun addServerFromSettingsReturnsToTheBudgetItem() {
        val root = root("settings-add")
        library(root).create("Home", "USD")
        val model = model(root)
        awaitMain { model.state.value.shell != null }
        model.settingsUi.show()
        model.settingsUi.selectPage(SettingsPage.BUDGET)

        model.onboarding.addServer()
        assertEquals(ShellRoute.OnboardingAddress, model.state.value.route)
        assertEquals(
            "",
            model.state.value.onboarding!!
                .progress.addressText,
        )
        // Back from the address page: nothing saved, budget item (with the server) showing.
        assertTrue(model.back())
        assertEquals(ShellRoute.Settings, model.state.value.route)
        assertEquals(SettingsPage.BUDGET, model.state.value.settingsPage)
        assertNull(model.state.value.onboarding)
        assertTrue(library(root).settings().instances.isEmpty())

        model.onboarding.addServer()
        model.onboarding.setAddress("budget.example.com")
        model.onboarding.check()
        awaitMain { model.state.value.route == ShellRoute.OnboardingSignIn }
        model.onboarding.setLabel("home server")
        model.onboarding.signIn(FakeTransport.PASSWORD)
        // Signing in goes on to the budget picker; back from it leaves the phone's budget alone.
        awaitMain { model.state.value.route == ShellRoute.OnboardingFiles }
        assertEquals("home server", library(root).settings().activeInstance()?.label)
        assertTrue(model.back())
        assertEquals(ShellRoute.Settings, model.state.value.route)
        assertEquals(SettingsPage.BUDGET, model.state.value.settingsPage)
        assertEquals(listOf("Home"), library(root).list().map { it.name })
        assertNull(model.state.value.onboarding)
        awaitMain { library(root).onboarding().read() == null }
    }

    @Test
    fun settingsAddServerResumesAfterARestart() {
        val root = root("settings-resume")
        library(root).create("Home", "USD")
        library(root).onboarding().write(
            app.duenorth.budget.core.OnboardingProgress(
                step = OnboardingStep.ADDRESS,
                path = OnboardingPath.SERVER,
                addressText = "budget.example.com",
                origin = app.duenorth.budget.core.OnboardingOrigin.SETTINGS,
            ),
        )
        val model = model(root)
        awaitMain { model.state.value.shell != null }
        assertEquals(ShellRoute.OnboardingAddress, model.state.value.route)
        assertEquals(
            "budget.example.com",
            model.state.value.onboarding!!
                .progress.addressText,
        )
        assertTrue(model.back())
        assertEquals(ShellRoute.Settings, model.state.value.route)
        assertEquals(SettingsPage.BUDGET, model.state.value.settingsPage)
    }

    @Test
    fun settingsPagesReturnToTheirItem() {
        val root = root("settings-return")
        library(root).create("Home", "USD")
        val model = model(root)
        awaitMain { model.state.value.shell != null }
        model.settingsUi.show()
        assertEquals(SettingsPage.BUDGET, model.state.value.settingsPage)

        model.settingsUi.selectPage(SettingsPage.ADVANCED)
        model.settingsUi.showEncryption(EncryptionMode.SET)
        assertEquals(ShellRoute.EncryptionPassword(EncryptionMode.SET), model.state.value.route)
        assertTrue(model.back())
        assertEquals(ShellRoute.Settings, model.state.value.route)
        assertEquals(SettingsPage.ADVANCED, model.state.value.settingsPage)

        // Setting a password returns to advanced and shows the budget as encrypted.
        model.settingsUi.showEncryption(EncryptionMode.SET)
        model.settingsUi.setEncryptionPassword("secret")
        awaitMain { model.state.value.route == ShellRoute.Settings && model.state.value.settingsUi.budgetEncrypted }
        assertEquals(SettingsPage.ADVANCED, model.state.value.settingsPage)

        model.settingsUi.showPayees()
        assertEquals(ShellRoute.Payees, model.state.value.route)
        assertTrue(model.back())
        assertEquals(SettingsPage.GENERAL, model.state.value.settingsPage)

        // New budget from settings opens it and comes back to the budget item.
        model.settingsUi.showCreate()
        model.budgetFiles.create("Trip", "EUR")
        awaitMain {
            model.state.value.shell
                ?.budgetName == "Trip"
        }
        assertEquals(ShellRoute.Settings, model.state.value.route)
        assertEquals(SettingsPage.BUDGET, model.state.value.settingsPage)
        assertFalse(model.state.value.settingsReturn)

        // Leaving settings and coming back starts on the budget item.
        model.settingsUi.selectPage(SettingsPage.APPEARANCE)
        assertTrue(model.back())
        assertEquals(ShellRoute.Home, model.state.value.route)
        model.settingsUi.show()
        assertEquals(SettingsPage.BUDGET, model.state.value.settingsPage)
    }

    @Test
    fun removingAServerAsksFirst() {
        val root = root("settings-remove")
        library(root).create("Home", "USD")
        val model = model(root)
        awaitMain { model.state.value.shell != null }
        model.settingsUi.show()
        model.onboarding.addServer()
        model.onboarding.setAddress("budget.example.com")
        model.onboarding.check()
        awaitMain { model.state.value.route == ShellRoute.OnboardingSignIn }
        model.onboarding.signIn(FakeTransport.PASSWORD)
        awaitMain { model.state.value.route == ShellRoute.OnboardingFiles }
        assertTrue(model.back())
        val id =
            library(root)
                .settings()
                .activeInstance()!!
                .id

        model.servers.requestRemove(id)
        assertEquals(ShellRoute.ConfirmRemoveInstance(id), model.state.value.route)
        assertTrue(model.back())
        assertEquals(1, library(root).settings().instances.size)

        model.servers.requestRemove(id)
        model.servers.confirmRemove()
        awaitMain { library(root).settings().instances.isEmpty() }
        assertEquals(ShellRoute.Settings, model.state.value.route)
        assertEquals(SettingsPage.BUDGET, model.state.value.settingsPage)
    }

    @Test
    fun pickingAServerBudgetFromSettingsReplacesThePhonesBudget() {
        val root = root("settings-pick")
        library(root).create("Home", "USD")
        transport.files += RemoteFile(fileId = "server-household", groupId = "g-1", name = "Household", encryptKeyId = null)
        transport.downloads["server-household"] = budgetBytes("Household")
        val model = model(root)
        awaitMain { model.state.value.shell != null }
        model.settingsUi.show()
        model.settingsUi.selectPage(SettingsPage.BUDGET)
        model.onboarding.addServer()
        model.onboarding.setAddress("budget.example.com")
        model.onboarding.check()
        awaitMain { model.state.value.route == ShellRoute.OnboardingSignIn }
        model.onboarding.signIn(FakeTransport.PASSWORD)
        awaitMain { model.state.value.route == ShellRoute.OnboardingFiles }
        assertEquals(
            listOf("Household"),
            model.state.value.remoteFiles
                .map { it.name },
        )

        // The confirmation names the budget being cleared; keep leaves it.
        model.onboarding.open(
            model.state.value.remoteFiles
                .single(),
        )
        awaitMain { model.state.value.route == ShellRoute.ConfirmReplaceBudget }
        assertEquals(
            listOf("Home"),
            model.state.value.budgetFiles.replaceBudgets
                .map { it.name },
        )
        assertTrue(model.back())
        assertEquals(ShellRoute.OnboardingFiles, model.state.value.route)
        assertEquals(listOf("Home"), library(root).list().map { it.name })

        model.onboarding.open(
            model.state.value.remoteFiles
                .single(),
        )
        awaitMain { model.state.value.route == ShellRoute.ConfirmReplaceBudget }
        model.budgetFiles.confirmReplaceBudget()
        awaitMain {
            model.state.value.shell
                ?.budgetName == "Household"
        }
        // A budget with no experimental choice yet asks first, then shows its home.
        awaitMain { model.state.value.route is ShellRoute.ExperimentalOffer }
        model.settingsUi.declineExperimentalOffer()
        assertEquals(ShellRoute.Home, model.state.value.route)
        assertEquals(listOf("Household"), library(root).list().map { it.name })
        assertEquals("server-household", library(root).settings().openBudgetId)
        assertNull(model.state.value.onboarding)
        awaitMain { library(root).onboarding().read() == null }
    }

    @Test
    fun switchingToASignedInServerOpensItsBudgetPicker() {
        val root = root("settings-switch")
        library(root).create("Home", "USD")
        val model = model(root)
        awaitMain { model.state.value.shell != null }
        model.settingsUi.show()
        model.onboarding.addServer()
        model.onboarding.setAddress("budget.example.com")
        model.onboarding.check()
        awaitMain { model.state.value.route == ShellRoute.OnboardingSignIn }
        model.onboarding.signIn(FakeTransport.PASSWORD)
        awaitMain { model.state.value.route == ShellRoute.OnboardingFiles }
        assertTrue(model.back())
        val id =
            library(root)
                .settings()
                .activeInstance()!!
                .id

        model.servers.confirmSwitch(id)
        awaitMain { model.state.value.route == ShellRoute.OnboardingFiles }
        assertTrue(model.back())
        assertEquals(ShellRoute.Settings, model.state.value.route)
        assertEquals(SettingsPage.BUDGET, model.state.value.settingsPage)
    }

    @Test
    fun firstRunPickOpensWithoutAsking() {
        transport.files += RemoteFile(fileId = "server-household", groupId = "g-1", name = "Household", encryptKeyId = null)
        transport.downloads["server-household"] = budgetBytes("Household")
        val (library, model) = model("first-pick")
        model.onboarding.chooseServer()
        model.onboarding.setAddress("budget.example.com")
        model.onboarding.check()
        awaitMain { model.state.value.route == ShellRoute.OnboardingSignIn }
        model.onboarding.signIn(FakeTransport.PASSWORD)
        awaitMain { model.state.value.route == ShellRoute.OnboardingFiles }
        model.onboarding.open(
            model.state.value.remoteFiles
                .single(),
        )
        awaitMain {
            model.state.value.shell
                ?.budgetName == "Household"
        }
        assertEquals(listOf("Household"), library.list().map { it.name })
        // The budget just picked offers its experimental features before its home.
        awaitMain { model.state.value.route is ShellRoute.ExperimentalOffer }
        assertNull((model.state.value.route as ShellRoute.ExperimentalOffer).current)
    }

    @Test
    fun aBudgetStillDownloadingTakesNoSecondPickAndBackWaits() {
        transport.files += RemoteFile(fileId = "server-household", groupId = "g-1", name = "Household", encryptKeyId = null)
        transport.downloads["server-household"] = budgetBytes("Household")
        val gate = java.util.concurrent.CountDownLatch(1)
        transport.downloadGate = gate
        val root = root("slow-download")
        val library = library(root)
        val model = model(root, io = Dispatchers.IO)
        model.onboarding.chooseServer()
        model.onboarding.setAddress("budget.example.com")
        model.onboarding.check()
        awaitMain { model.state.value.route == ShellRoute.OnboardingSignIn }
        model.onboarding.signIn(FakeTransport.PASSWORD)
        awaitMain { model.state.value.route == ShellRoute.OnboardingFiles }
        val file =
            model.state.value.remoteFiles
                .single()
        model.onboarding.open(file)
        awaitMain { transport.downloadCount.get() == 1 }
        assertEquals(file, model.state.value.budgetFiles.opening)
        // A second tap while it downloads starts nothing, and back keeps the page that says how far it got.
        model.onboarding.open(file)
        assertTrue(model.back())
        assertEquals(ShellRoute.OnboardingFiles, model.state.value.route)
        settleMain()
        assertEquals(1, transport.downloadCount.get())
        gate.countDown()
        awaitMain {
            model.state.value.shell
                ?.budgetName == "Household"
        }
        assertNull(model.state.value.budgetFiles.opening)
        assertEquals(1, transport.downloadCount.get())
        assertEquals(listOf("Household"), library.list().map { it.name })
    }

    @Test
    fun settingUpAsksEvenWhenTheBudgetAlreadyChose() {
        // The choice syncs with the file, so a budget answered on another phone still asks while setting up.
        transport.files += RemoteFile(fileId = "server-household", groupId = "g-1", name = "Household", encryptKeyId = null)
        transport.downloads["server-household"] =
            budgetBytes("Household") { source, id -> source.setPreference(id, "flags.experimental", "true") }
        val (library, model) = model("first-pick-chosen")
        model.onboarding.chooseServer()
        model.onboarding.setAddress("budget.example.com")
        model.onboarding.check()
        awaitMain { model.state.value.route == ShellRoute.OnboardingSignIn }
        model.onboarding.signIn(FakeTransport.PASSWORD)
        awaitMain { model.state.value.route == ShellRoute.OnboardingFiles }
        model.onboarding.open(
            model.state.value.remoteFiles
                .single(),
        )
        awaitMain { model.state.value.route is ShellRoute.ExperimentalOffer }
        assertEquals(true, (model.state.value.route as ShellRoute.ExperimentalOffer).current)
        // Turning them off here saves off on the budget.
        model.settingsUi.declineExperimentalOffer()
        assertEquals(ShellRoute.Home, model.state.value.route)
        awaitMain { !library.readFormatPrefs("server-household").experimental }
    }

    @Test
    fun aBareAddressThatOnlyAnswersOverHttpAsksBeforeSigningIn() {
        val httpOnly =
            ProbeHttp { url ->
                if (url.startsWith("https://")) throw IOException("refused")
                readyHttp.get(url)
            }
        val (_, model) = model("http-only", http = httpOnly)
        model.onboarding.chooseServer()
        model.onboarding.setAddress("budget.lan")
        model.onboarding.check()
        awaitMain {
            model.state.value.onboarding
                ?.addressError != null
        }
        val ui = model.state.value.onboarding!!
        assertEquals(OnboardingCopy.HTTP_ONLY, ui.addressError)
        assertEquals("http://budget.lan", ui.progress.addressText)
        assertNull(ui.progress.readyAddress)
        assertEquals(ShellRoute.OnboardingAddress, model.state.value.route)

        // `next` again is the person choosing http://.
        model.onboarding.check()
        awaitMain { model.state.value.route == ShellRoute.OnboardingSignIn }
        assertEquals(
            "http://budget.lan",
            model.state.value.onboarding!!
                .progress.readyAddress,
        )
    }

    /** An Actual file made on another "phone", as the server would hand it back. */
    private fun budgetBytes(
        name: String,
        prepare: (BudgetLibrary, String) -> Unit = { _, _ -> },
    ): ByteArray {
        val source = root("source-$name")
        val made = library(source).create(name, "USD") as app.duenorth.budget.core.CreateResult.Created
        prepare(library(source), made.id)
        return File(source, "${made.id}/db.sqlite").readBytes()
    }

    private fun model(
        name: String,
        http: ProbeHttp = readyHttp,
    ): Pair<BudgetLibrary, ShellViewModel> {
        val root = root(name)
        return library(root) to model(root, http)
    }

    private fun model(
        root: File,
        http: ProbeHttp = readyHttp,
        io: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Main,
    ): ShellViewModel {
        val library = library(root)
        val sync = SyncCoordinator(library, transport, MemorySecretStore(), clock)
        val model = ShellViewModel(library, sync, probe = ServerProbe(http), io = io)
        awaitMain { !model.state.value.loading }
        return model
    }

    private fun root(name: String): File =
        File(RuntimeEnvironment.getApplication().filesDir, "onboarding-$name").apply {
            deleteRecursively()
            mkdirs()
        }

    private fun library(root: File) = BudgetLibrary(root, AndroidSessionOpener(), clock)

    private val clock = BudgetClock { LocalDate.of(2026, 10, 14) }

    private val readyHttp =
        ProbeHttp { url ->
            if (url.endsWith("/account/needs-bootstrap")) {
                ProbeResponse(200, """{"status":"ok","data":{"bootstrapped":true,"loginMethod":"password"}}""")
            } else {
                ProbeResponse(404, "")
            }
        }

    private class FakeTransport : ActualTransport {
        val logins = mutableListOf<String>()
        val files = mutableListOf<RemoteFile>()
        val downloads = mutableMapOf<String, ByteArray>()
        val uploads = java.util.Collections.synchronizedList(mutableListOf<String>())

        /** When set, each download waits for it to open: a slow connection. */
        @Volatile
        var downloadGate: java.util.concurrent.CountDownLatch? = null
        val downloadCount =
            java.util.concurrent.atomic
                .AtomicInteger()

        override fun login(
            address: String,
            password: String,
        ): String {
            logins += address
            if (password != PASSWORD) throw SyncAuthException(SyncCopy.SIGN_IN_FAILED)
            return "token"
        }

        override fun loginMethods(address: String): List<String> = listOf("password")

        override fun beginOpenId(
            address: String,
            returnUrl: String,
        ): String = throw IOException("no browser")

        override fun listFiles(
            address: String,
            token: String,
        ): List<RemoteFile> = files.toList()

        override fun download(
            address: String,
            token: String,
            fileId: String,
            onProgress: (received: Long, total: Long) -> Unit,
        ): ByteArray {
            downloadCount.incrementAndGet()
            downloadGate?.await(10, java.util.concurrent.TimeUnit.SECONDS)
            return downloads[fileId] ?: throw IOException("no files")
        }

        override fun upload(
            address: String,
            token: String,
            fileId: String,
            groupId: String?,
            name: String,
            bytes: ByteArray,
        ): String {
            uploads += name
            return "group-1"
        }

        override fun sync(
            address: String,
            token: String,
            body: ByteArray,
        ): ByteArray = throw IOException("offline")

        override fun encryptionKey(
            address: String,
            token: String,
            fileId: String,
        ): KeyMaterial? = null

        companion object {
            const val PASSWORD = "server-secret"
        }
    }
}
