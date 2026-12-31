package app.aaps.plugins.sync.garmin

import android.content.Context
import androidx.annotation.VisibleForTesting
import app.aaps.core.data.model.BS
import app.aaps.core.data.model.CA
import app.aaps.core.data.model.EB
import app.aaps.core.data.model.GV
import app.aaps.core.data.model.GlucoseUnit
import app.aaps.core.data.model.RM
import app.aaps.core.data.model.TB
import app.aaps.core.data.model.TT
import app.aaps.core.data.plugin.PluginType
import app.aaps.core.interfaces.InterfacesStrings
import app.aaps.core.interfaces.configuration.Config
import app.aaps.core.interfaces.bolus.BatchExecutor
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.plugin.PluginBase
import app.aaps.core.interfaces.plugin.PluginBaseWithPreferences
import app.aaps.core.interfaces.plugin.PluginDescription
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.rx.collectResilient
import app.aaps.core.interfaces.sharedPreferences.KeyValueStore
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.ui.compose.icons.IcPluginGarmin
import app.aaps.core.ui.compose.preference.PreferenceSubScreenDef
import app.aaps.plugins.sync.SyncStrings
import app.aaps.plugins.sync.garmin.keys.GarminBooleanKey
import app.aaps.plugins.sync.garmin.keys.GarminIntKey
import app.aaps.plugins.sync.garmin.keys.GarminStringKey
import app.aaps.plugins.sync.wear.wearintegration.endTimeForWatch
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.IntKey
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.binding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.net.HttpURLConnection
import java.net.SocketAddress
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt
import kotlin.reflect.KClass

/** Support communication with Garmin devices.
 *
 * This plugin supports sending glucose values to Garmin devices and receiving
 * carbs, heart rate, steps, pump disconnect events, temp targets, boluses, scenes and exercise from the device. It communicates
 * via HTTP on localhost or Garmin's native CIQ library.
 *
 * On a client it only shows values: carbs and pump connect or disconnect from the
 * watch are refused there, see [refuseOnClient].
 * Push-to-pull (the registry of watch apps and the push throttle) is in GarminV2Push,
 * steps are in GarminSteps, temp targets from the watch are in GarminTempTarget, boluses in
 * GarminBolus, scenes in GarminScene, exercise in GarminExercise.
 */
@ContributesIntoMap(AppScope::class, binding = binding<PluginBase>())
@IntKey(370)
@SingleIn(AppScope::class)
@Inject
class GarminPlugin(
    aapsLogger: AAPSLogger,
    rh: TextResolver,
    preferences: Preferences,
    private val sp: KeyValueStore,
    private val context: Context,
    private val loopHub: LoopHub,
    private val persistenceLayer: PersistenceLayer,
    private val config: Config,
    notificationManager: NotificationManager,
    batchExecutor: BatchExecutor,
    /** Bolus wizard, Quick Wizard and stop bolus from the watch. See GarminBolus.kt. */
    private val garminBolus: GarminBolus,
    /** Scenes from the watch. See GarminScene.kt. */
    private val garminScene: GarminScene
) : PluginBaseWithPreferences(
    pluginDescription = PluginDescription()
        .mainType(PluginType.SYNC)
        .icon(IcPluginGarmin)
        .pluginName(SyncStrings.garmin)
        .description(SyncStrings.garmin_description),
    ownPreferences = GarminStringKey.entries + GarminBooleanKey.entries + GarminIntKey.entries,
    aapsLogger, rh, preferences, notificationManager
) {

    /** HTTP Server for local HTTP server communication (device app requests values) .*/
    private var server: HttpServer? = null

    /** Dynamic app discovery and push throttling for the V2
     *  push-to-pull path. See GarminV2Push.kt. */
    @VisibleForTesting
    val garminV2Push = GarminV2Push(aapsLogger, sp) { clock.millis() }

    /** Step counts from the watch (/get?steps=...). See GarminSteps.kt. */
    @VisibleForTesting
    val garminSteps = GarminSteps(aapsLogger, sp, loopHub, { clock })

    /** Workout from the watch, stored as a Careportal Exercise event (/exercise). See GarminExercise.kt. */
    @VisibleForTesting
    val garminExercise = GarminExercise(
        aapsLogger, persistenceLayer, { loopHub.glucoseUnit }, { config.AAPSCLIENT },
        { refuseOnClient(rh.gs(SyncStrings.garmin_exercise_not_on_client)) }
    ) { clock.millis() }

    /** Temp target from the watch (/tt/prepare, /tt/commit). See GarminTempTarget.kt. */
    @VisibleForTesting
    val garminTempTarget = GarminTempTarget(aapsLogger, preferences, rh, batchExecutor, { loopHub.temporaryTarget }, { loopHub.glucoseUnit }) { clock.millis() }

    companion object {
        // The AAPS key in a logged request (?key=... / &key=...).
        private val KEY_IN_QUERY = Regex("(?<=[?&])key=[^&]+")

        /** Replaces a non-empty AAPS key in [s] with "***", so logs can be shared. */
        @VisibleForTesting
        fun maskKey(s: String) = KEY_IN_QUERY.replace(s, "key=***")

        /** Commands blocked after wrong PINs (not in HttpURLConnection). */
        const val HTTP_TOO_MANY_REQUESTS = 429

        /** Longest /get?wait=: a longer wait only holds a server thread. */
        private const val MAX_WAIT_SEC = 120L

        // Database types whose changes trigger a push (debounced).
        // GV is not here: a new glucose value pushes at once in onNewBloodGlucose().
        private val PUSH_TRIGGER_TYPES: Set<KClass<*>> =
            setOf(BS::class, CA::class, TT::class, TB::class, EB::class, RM::class)

        // Longer than GarminV2Push.MIN_PUSH_INTERVAL_MS (3 s), so a loop result that arrives
        // right after a new BG is not throttled away by the BG push.
        private const val PUSH_TRIGGER_DEBOUNCE_MS = 3_500L
    }

    @VisibleForTesting
    var garminMessengerField: GarminMessenger? = null
    val garminMessenger: GarminMessenger
        get() {
            return synchronized(this) {
                garminMessengerField ?: createGarminMessenger().also { garminMessengerField = it }
            }
        }

    private fun resetGarminMessenger() {
        synchronized(this) {
            garminMessengerField?.dispose()
            garminMessengerField = null
        }
    }

    /** Garmin ConnectIQ application id for native communication. Phone pushes values. */
    private val glucoseAppIds = mapOf(
        "C9E90EE7E6924829A8B45E7DAFFF5CB4" to "GlucoseWatch_Dev",
        "1107CA6C2D5644B998D4BCB3793F2B7C" to "GlucoseDataField_Dev",
        "928FE19A4D3A4259B50CB6F9DDAF0F4A" to "GlucoseWidget_Dev",
        "662DFCF7F5A147DE8BD37F09574ADB11" to "GlucoseWatch",
        "815C7328C21248C493AD9AC4682FE6B3" to "GlucoseDataField",
        "4BDDCC1740084A1FAB83A3B2E2FCF55B" to "GlucoseWidget",
    )

    private fun onMessengerConnected() {
        aapsLogger.info(LTag.GARMIN, "Garmin messenger connected")
        scope.launch { sendPhoneAppMessageV2() }
    }

    @VisibleForTesting
    var scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @VisibleForTesting
    var clock: Clock = Clock.systemUTC()

    private val valueLock = ReentrantLock()

    @VisibleForTesting
    var newValue: Condition = valueLock.newCondition()
    private var lastGlucoseValueTimestamp: Long? = null
    private val glucoseUnitStr get() = if (loopHub.glucoseUnit == GlucoseUnit.MGDL) "mgdl" else "mmoll"
    private val garminAapsKey get() = preferences.get(GarminStringKey.RequestKey)

    /**
     * The remote control PIN for commands. Unlike the AAPS key it is never sent to a watch: the AAPS key goes out
     * with every push, to any watch app that has called the open /get.
     */
    private val garminCommandKey get() = preferences.get(GarminStringKey.CommandKey)

    /** Wrong remote control PINs, counted over all requests. See GarminKeyGuard.kt. */
    @VisibleForTesting
    val keyGuard = GarminKeyGuard { clock.millis() }

    private fun setupGarminMessenger() {
        val old: GarminMessenger?
        synchronized(this) {
            old = garminMessengerField
            garminMessengerField = createGarminMessenger()
        }
        old?.dispose()
    }

    private fun createGarminMessenger(): GarminMessenger {
        val enableDebug = false
        aapsLogger.info(LTag.GARMIN, "initialize IQ messenger in debug=$enableDebug")
        return GarminMessenger(
            aapsLogger, context, glucoseAppIds, { _, _ -> }, true, enableDebug,
            onConnected = ::onMessengerConnected
        )
    }

    @OptIn(FlowPreview::class)
    override suspend fun onStart() {
        super.onStart()
        running = true
        aapsLogger.info(LTag.GARMIN, "start")
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        preferences.observe(GarminBooleanKey.LocalHttpServer)
            .drop(1)
            .collectResilient(scope, aapsLogger, LTag.GARMIN) { setupHttpServer() }
        preferences.observe(GarminIntKey.LocalHttpPort)
            .drop(1)
            .collectResilient(scope, aapsLogger, LTag.GARMIN) { setupHttpServer() }
        preferences.observe(GarminStringKey.RequestKey)
            .drop(1)
            .collectResilient(scope, aapsLogger, LTag.GARMIN) {
                sendPhoneAppMessage()
                sendPhoneAppMessageV2()
            }
        persistenceLayer.observeChanges(GV::class)
            .collectResilient(scope, aapsLogger, LTag.GARMIN, block = ::onNewBloodGlucose)
        // Treatments, carbs, temp targets, temp basals and running mode changes push to the
        // watch. They are debounced: one loop cycle can change several of them within
        // milliseconds (an SMB both stores a bolus and changes the temp basal), and one push
        // is enough.
        persistenceLayer.observeAnyChange()
            .filter { changed -> changed.any { it in PUSH_TRIGGER_TYPES } }
            .debounce(PUSH_TRIGGER_DEBOUNCE_MS)
            .collectResilient(scope, aapsLogger, LTag.GARMIN) { onLoopDataChanged() }
        setupHttpServer()
        // As in the original Garmin plugin, the Connect IQ messenger (the binding to Garmin
        // Connect) only runs when something uses it: an AAPS key is set - the key is sent to
        // the watch apps - or a push-to-pull watch face has polled within the last 15 min.
        // Otherwise AAPS stays out of Garmin Connect, as before, for users of HTTP-only
        // watch faces, data fields or xDrip. A push watch face that polls later starts
        // it (ensureGarminMessenger in onGetBloodGlucose).
        if (garminAapsKey.isNotEmpty() || garminV2Push.getActiveV2AppIds().isNotEmpty()) {
            setupGarminMessenger()
        }
    }

    /** False after onStop. See ensureGarminMessenger. */
    @Volatile private var running = false

    /** Starts the messenger if it is not running yet. Called when a push-to-pull
     *  watch face polls, so the next push can reach it: binding to Garmin Connect
     *  takes a moment, and the next push (new BG) comes up to 5 min later. */
    private fun ensureGarminMessenger() {
        // running: a /get still in progress while the plugin stops must not start
        // a new messenger after onStop has disposed the old one.
        if (!running || garminMessengerField != null) return
        synchronized(this) {
            // Checked again under the lock: onStop may have run since the check above.
            // resetGarminMessenger takes the same lock, so a messenger made here is
            // either disposed by it or not made at all.
            if (running && garminMessengerField == null) {
                aapsLogger.info(LTag.GARMIN, "push watch face registered, starting IQ messenger")
                garminMessengerField = createGarminMessenger()
            }
        }
    }

    /** The messenger for a V2 push: the one that runs, or a new one while the plugin
     *  runs. Null after onStop - a push that was still under way when the plugin
     *  stopped must not start a new messenger, as nothing would dispose it. */
    private fun messengerForPush(): GarminMessenger? = synchronized(this) {
        garminMessengerField ?: if (running) garminMessenger else null
    }

    private fun setupHttpServer() {
        setupHttpServer(Duration.ZERO)
    }

    @VisibleForTesting
    fun setupHttpServer(wait: Duration) {
        if (preferences.get(GarminBooleanKey.LocalHttpServer)) {
            val port = preferences.get(GarminIntKey.LocalHttpPort)
            if (server != null && server?.port == port) return
            aapsLogger.info(LTag.GARMIN, "starting HTTP server on $port")
            server?.close()
            server = HttpServer(aapsLogger, port).apply {
                registerEndpoint("/get", requestHandler(::onGetBloodGlucose))
                registerEndpoint("/carbs", requestHandler(::onPostCarbs, keyRequired = true))
                registerEndpoint("/connect", requestHandler(::onConnectPump, keyRequired = true))
                registerEndpoint("/sgv.json", requestHandler(::onSgv))
                registerEndpoint("/tt/prepare", requestHandler(garminTempTarget::prepare, keyRequired = true))
                registerEndpoint("/tt/commit", requestHandler(garminTempTarget::commit, keyRequired = true))
                registerEndpoint("/wizard/prepare", requestHandler(garminBolus::prepareWizard, keyRequired = true))
                registerEndpoint("/qw/list", requestHandler(garminBolus::quickWizardList, keyRequired = true))
                registerEndpoint("/qw/prepare", requestHandler(garminBolus::prepareQuickWizard, keyRequired = true))
                registerEndpoint("/treatment/prepare", requestHandler(garminBolus::prepareTreatment, keyRequired = true))
                registerEndpoint("/bolus/commit", requestHandler(garminBolus::commit, keyRequired = true))
                registerEndpoint("/bolus/discard", requestHandler(garminBolus::discard, keyRequired = true))
                // Stop still works with the right PIN while wrong PINs block the other commands.
                registerEndpoint("/bolus/stop", requestHandler(garminBolus::stop, keyRequired = true, allowWhileLocked = true, stopSlot = true))
                registerEndpoint("/scene/list", requestHandler(garminScene::list, keyRequired = true))
                registerEndpoint("/scene/prepare", requestHandler(garminScene::prepare, keyRequired = true))
                registerEndpoint("/scene/commit", requestHandler(garminScene::commit, keyRequired = true))
                registerEndpoint("/scene/stop", requestHandler(garminScene::stop, keyRequired = true))
                // Only a record for graph and Nightscout, no treatment: open like /get.
                registerEndpoint("/exercise", requestHandler(garminExercise::log))
                registerEndpoint("/status", requestHandler({
                    garminBolus.status(loopHub.temporaryTarget != null).also {
                        garminScene.addStatus(it)
                        // The unit the watch shows and sends a manual temp target in.
                        it.addProperty("units", if (loopHub.glucoseUnit == GlucoseUnit.MGDL) "mgdl" else "mmol")
                    }.toString()
                // Only reads: the stop screen keeps its progress while wrong PINs block the commands.
                }, keyRequired = true, allowWhileLocked = true))
                awaitReady(wait)
            }
        } else if (server != null) {
            aapsLogger.info(LTag.GARMIN, "stopping HTTP server")
            server?.close()
            server = null
        }
    }

    override suspend fun onStop() {
        running = false
        scope.cancel()
        aapsLogger.info(LTag.GARMIN, "Stop")
        resetGarminMessenger()
        server?.close()
        server = null
        super.onStop()
    }

    /** Receive new blood glucose events.
     *
     * Stores new blood glucose values in lastGlucoseValue to make sure we return
     * these values immediately when values are requested by Garmin device.
     * Sends a message to the Garmin devices via the ciqMessenger. */
    @VisibleForTesting
    fun onNewBloodGlucose(glucoseValues: List<GV>) {
        val timestamp = glucoseValues.maxOfOrNull { it.timestamp } ?: return
        var isNew = false
        valueLock.withLock {
            if ((lastGlucoseValueTimestamp ?: 0) >= timestamp) return
            lastGlucoseValueTimestamp = timestamp
            isNew = true
            newValue.signalAll()
        }
        // Push outside the lock - sendPhoneAppMessageV2() talks to the Connect IQ
        // SDK, which shouldn't happen while holding valueLock (used elsewhere for
        // the HTTP long-poll wait).
        if (isNew) {
            aapsLogger.info(LTag.GARMIN, "onNewBloodGlucose ${Date(timestamp)}")
            sendPhoneAppMessageV2(force = true)
        }
    }

    /** Treatment, carbs, temp target, temp basal or running mode changed (debounced). */
    @VisibleForTesting
    fun onLoopDataChanged() {
        aapsLogger.info(LTag.GARMIN, "loop push")
        sendPhoneAppMessageV2()
    }

    @VisibleForTesting
    fun onConnectDevice(device: GarminDevice) {
        if (garminAapsKey.isNotEmpty()) {
            aapsLogger.info(LTag.GARMIN, "onConnectDevice $device sending glucose")
            sendPhoneAppMessage(device)
        }
    }

    private fun sendPhoneAppMessage(device: GarminDevice) {
        garminMessenger.sendMessage(device, getGlucoseMessage())
    }

    private fun sendPhoneAppMessage() {
        garminMessenger.sendMessage(getGlucoseMessage())
    }

    private fun sendPhoneAppMessageV2(force: Boolean = false) {
        val now = clock.millis()
        val prev = garminV2Push.lastV2PushAt.get()
        if (!force && now - prev < GarminV2Push.MIN_PUSH_INTERVAL_MS) return

        // Only apps that have polled within PUSH_ACTIVE_WINDOW_MS are pushed to.
        // An app that has fallen out of that window is not running, so a push cannot
        // reach it anyway - it re-registers itself the moment it polls again.
        val activeIds = garminV2Push.getActiveV2AppIds()
        if (activeIds.isEmpty()) return

        if (!garminV2Push.lastV2PushAt.compareAndSet(prev, now)) return
        val messenger = messengerForPush() ?: return
        messenger.sendMessage(garminV2Push.getGlucoseMessageV2(garminAapsKey), activeIds)
    }

    @VisibleForTesting
    fun getGlucoseMessage() = mapOf<String, Any>(
        "key" to garminAapsKey,
        "command" to "glucose",
        "profile" to loopHub.currentProfileName.first().toString(),
        "encodedGlucose" to encodedGlucose(getGlucoseValues()),
        "remainingInsulin" to loopHub.insulinOnboard,
        "remainingBasalInsulin" to loopHub.insulinBasalOnboard,
        "glucoseUnit" to glucoseUnitStr,
        "temporaryBasalRate" to
            (loopHub.temporaryBasal.takeIf(java.lang.Double::isFinite) ?: 1.0),
        "connected" to loopHub.isConnected,
        "timestamp" to clock.instant().epochSecond
    )

    /** Gets the last 2+ hours of glucose values. */
    @VisibleForTesting
    fun getGlucoseValues(): List<GV> {
        val from = clock.instant().minus(Duration.ofHours(2).plusMinutes(9))
        return loopHub.getGlucoseValues(from, true)
    }

    /** Get the last 2+ hours of glucose values and waits in case a new value should arrive soon. */
    private fun getGlucoseValues(maxWait: Duration): List<GV> {
        val glucoseFrequency = Duration.ofMinutes(5)
        val glucoseValues = getGlucoseValues()
        val last = glucoseValues.lastOrNull() ?: return emptyList()
        val delay = Duration.ofMillis(clock.millis() - last.timestamp)
        return if (!maxWait.isZero
            && delay > glucoseFrequency
            && delay < glucoseFrequency.plusMinutes(1)
        ) {
            valueLock.withLock {
                aapsLogger.debug(LTag.GARMIN, "waiting for new glucose (delay=$delay)")
                newValue.awaitNanos(maxWait.toNanos())
            }
            getGlucoseValues()
        } else {
            glucoseValues
        }
    }

    private fun encodedGlucose(glucoseValues: List<GV>): String {
        val encodedGlucose = DeltaVarEncodedList(glucoseValues.size * 16, 2)
        for (glucose: GV in glucoseValues) {
            val timeSec: Int = (glucose.timestamp / 1000).toInt()
            val glucoseMgDl: Int = glucose.value.roundToInt()
            encodedGlucose.add(timeSec, glucoseMgDl)
        }
        return encodedGlucose.encodedBase64()
    }

    @VisibleForTesting
    fun requestHandler(
        action: (URI) -> CharSequence, keyRequired: Boolean = false, allowWhileLocked: Boolean = false, stopSlot: Boolean = false
    ) = { caller: SocketAddress, uri: URI, _: String? ->
        // Reading (/get, /sgv.json) is open: any app on the phone could read the same values
        // elsewhere, and the watch faces and data fields then need no key. Everything that
        // changes treatment (/carbs, /connect, temp target, bolus, scenes) needs the remote control PIN,
        // and is refused while it is not set, because any app on the phone can call localhost.
        val check = if (keyRequired) keyGuard.check(garminCommandKey, getQueryParameter(uri, "key"), allowWhileLocked, stopSlot)
        else GarminKeyGuard.Result.OK
        when (check) {
            GarminKeyGuard.Result.NO_KEY     -> {
                aapsLogger.warn(LTag.GARMIN, "No remote control PIN set, refused ${uri.path} from $caller")
                HttpURLConnection.HTTP_FORBIDDEN to "{}"
            }

            GarminKeyGuard.Result.WRONG      -> {
                aapsLogger.warn(LTag.GARMIN, "Invalid remote control PIN from $caller for ${uri.path}")
                HttpURLConnection.HTTP_UNAUTHORIZED to "{}"
            }

            GarminKeyGuard.Result.LOCKED_NOW -> {
                // Another app on the phone may be guessing the PIN; the watch shows "locked" from now on.
                aapsLogger.warn(LTag.GARMIN, "${GarminKeyGuard.MAX_FAILURES} wrong remote control PINs, commands blocked for 15 min")
                HTTP_TOO_MANY_REQUESTS to "{}"
            }

            GarminKeyGuard.Result.LOCKED     -> {
                aapsLogger.warn(LTag.GARMIN, "Commands blocked after wrong PINs, refused ${uri.path} from $caller")
                HTTP_TOO_MANY_REQUESTS to "{}"
            }

            GarminKeyGuard.Result.OK         -> {
                aapsLogger.info(LTag.GARMIN, "get from $caller resp , req: ${maskKey(uri.toString())}")
                HttpURLConnection.HTTP_OK to action(uri).also {
                    aapsLogger.info(LTag.GARMIN, "get from $caller resp , req: ${maskKey(uri.toString())}, result: $it")
                }
            }
        }
    }

    /** Responses to get glucose value request by the device.
     *
     * Also, gets the heart rate readings from the device.
     */
    @VisibleForTesting
    fun onGetBloodGlucose(uri: URI): CharSequence {
        receiveHeartRate(uri)
        garminSteps.receive(uri)

        val rawAppId = getQueryParameter(uri, "appId")
        if (!rawAppId.isNullOrEmpty()) {
            val appId = rawAppId.uppercase()
            if (garminV2Push.matchesAppIdFormat(appId)) {
                garminV2Push.registerOrTouchDynamicApp(appId)
                ensureGarminMessenger()
            } else {
                aapsLogger.debug(LTag.GARMIN, "Ignoring malformed appId: $rawAppId")
            }
        }

        val waitSec = getQueryParameter(uri, "wait", 0L).coerceIn(0L, MAX_WAIT_SEC)
        val glucoseValues = getGlucoseValues(Duration.ofSeconds(waitSec))
        val jo = JsonObject()
        jo.addProperty("encodedGlucose", encodedGlucose(glucoseValues))
        jo.addProperty("remainingInsulin", loopHub.insulinOnboard)
        jo.addProperty("remainingBasalInsulin", loopHub.insulinBasalOnboard)
        // Left out while AAPS has no COB (displayCob is null, e.g. before the first
        // IOB/COB calculation after a start). Sending 0.0 would make the watch show 0 g;
        // without the field the watch keeps the last value.
        loopHub.carbsOnboard?.let { jo.addProperty("carbsOnBoard", it) }
        loopHub.lowGlucoseMark.takeIf { it > 0.0 }?.let {
            jo.addProperty("lowGlucoseMark", it.roundToInt())
        }
        loopHub.highGlucoseMark.takeIf { it > 0.0 }?.let {
            jo.addProperty("highGlucoseMark", it.roundToInt())
        }
        jo.addProperty("glucoseUnit", glucoseUnitStr)
        loopHub.temporaryBasal.also {
            if (!it.isNaN()) jo.addProperty("temporaryBasalRate", it)
        }
        // The overview's loop icon, from the same source as the phone and Wear
        loopHub.insulinNow?.let {
            jo.addProperty("insulinDirection", it.direction.name)
            jo.addProperty("insulinRate", it.rateText)
            jo.addProperty("insulinSmb", it.smbText)
        }
        loopHub.smbState?.let { jo.addProperty("smbState", it.name) }
        loopHub.temporaryTarget?.let {
            jo.addProperty("temporaryTargetActive", true)
            jo.addProperty("temporaryTargetLow", it.lowTarget.roundToInt())
            jo.addProperty("temporaryTargetHigh", it.highTarget.roundToInt())
            jo.addProperty("temporaryTargetReason", it.reason.text)
            // A scene without a duration has no end (end is Long.MAX_VALUE), so the field is left out.
            if (it.hasEnd) jo.addProperty("temporaryTargetEndSec", it.end / 1000)
            jo.addProperty("temporaryTargetDurationMin", it.duration / 60000)
        } ?: jo.addProperty("temporaryTargetActive", false)
        loopHub.pumpStatus?.let { ps ->
            ps.reservoir?.let { jo.addProperty("reservoir", it.roundToInt()) }
            jo.addProperty("reservoirLevel", ps.reservoirLevel)
            // The watch counts the age itself from this, so it stays right between fetches.
            ps.cannulaChange?.let { jo.addProperty("cannulaChangeSec", it.epochSecond) }
            jo.addProperty("cannulaWarnH", ps.cannulaWarnHours)
            jo.addProperty("cannulaCritH", ps.cannulaCritHours)
        }
        jo.addProperty("connected", loopHub.isConnected)
        // Same record and end-time rule as Wear, so watch and phone agree. The mode name tells the
        // watch more than the old on/off flag (suspended, disconnected and disabled differ).
        val runningMode = loopHub.runningMode
        jo.addProperty("runningMode", runningMode.mode.name)
        // endTimeForWatch is null for a permanent or open-ended mode (a pump suspend is stored with a
        // huge duration), so the field is left out and the watch shows no bogus remaining time.
        runningMode.endTimeForWatch()?.let { jo.addProperty("runningModeEnd", it / 1000) }
        jo.addProperty("timestamp", clock.instant().epochSecond)
        jo.addProperty("profile", loopHub.currentProfileName.first().toString())
        return jo.toString()
    }

    // Decodes each value exactly once (see URI.queryParameter in GarminQuery.kt).
    // POST form bodies stay encoded, as in the original Garmin plugin - HttpServer builds
    // their URI with extra quoting.
    private fun getQueryParameter(uri: URI, name: String): String? = uri.queryParameter(name)

    private fun getQueryParameter(
        uri: URI,
        @Suppress("SameParameterValue") name: String,
        @Suppress("SameParameterValue") defaultValue: Boolean
    ): Boolean {
        return when (getQueryParameter(uri, name)?.lowercase()) {
            "true"  -> true
            "false" -> false
            else    -> defaultValue
        }
    }

    private fun getQueryParameter(
        uri: URI, name: String,
        @Suppress("SameParameterValue") defaultValue: Long
    ): Long {
        val value = getQueryParameter(uri, name)
        return try {
            if (value.isNullOrEmpty()) defaultValue else value.toLong()
        } catch (_: NumberFormatException) {
            aapsLogger.error(LTag.GARMIN, "invalid $name value '$value'")
            defaultValue
        }
    }

    private fun toLong(v: Any?) = (v as? Number?)?.toLong() ?: 0L

    @VisibleForTesting
    fun receiveHeartRate(msg: Map<String, Any>, test: Boolean) {
        val avg: Int = msg.getOrDefault("hr", 0) as Int
        val samplingStartSec: Long = toLong(msg["hrStart"])
        val samplingEndSec: Long = toLong(msg["hrEnd"])
        val device: String? = msg["device"] as String?
        receiveHeartRate(
            Instant.ofEpochSecond(samplingStartSec), Instant.ofEpochSecond(samplingEndSec),
            avg, device, test
        )
    }

    @VisibleForTesting
    fun receiveHeartRate(uri: URI) {
        val avg: Int = getQueryParameter(uri, "hr", 0L).toInt()
        val samplingStartSec: Long = getQueryParameter(uri, "hrStart", 0L)
        val samplingEndSec: Long = getQueryParameter(uri, "hrEnd", 0L)
        val device: String? = getQueryParameter(uri, "device")
        receiveHeartRate(
            Instant.ofEpochSecond(samplingStartSec), Instant.ofEpochSecond(samplingEndSec),
            avg, device, getQueryParameter(uri, "test", false)
        )
    }

    private fun receiveHeartRate(
        samplingStart: Instant, samplingEnd: Instant,
        avg: Int, device: String?, test: Boolean
    ) {
        // Most requests carry no heart rate at all (no hr/hrStart parameters) - nothing
        // to log or store then.
        if (avg <= 0 && samplingStart == Instant.ofEpochMilli(0L)) return
        aapsLogger.info(LTag.GARMIN, "average heart rate $avg BPM $samplingStart to $samplingEnd")
        if (test) return
        if (avg > 10 && samplingStart > Instant.ofEpochMilli(0L) && samplingEnd > samplingStart) {
            loopHub.storeHeartRate(samplingStart, samplingEnd, avg, device)
        } else if (avg > 0) {
            aapsLogger.warn(LTag.GARMIN, "Skip saving invalid HR $avg $samplingStart..$samplingEnd")
        }
    }

    /** Handles carb notification from the device. */
    @VisibleForTesting
    fun onPostCarbs(uri: URI): CharSequence {
        // Carbs make the loop give insulin, so they need the same switch as a bolus from the watch.
        if (!preferences.get(GarminBooleanKey.BolusFromWatch)) {
            aapsLogger.warn(LTag.GARMIN, "carbs from the watch refused: not allowed in the Garmin settings")
            return ""
        }
        postCarbs(getQueryParameter(uri, "carbs", 0L).toInt())
        return ""
    }

    private fun postCarbs(carbs: Int) {
        if (carbs > 0) {
            if (config.AAPSCLIENT)
                refuseOnClient(rh.gs(SyncStrings.garmin_carbs_not_on_client, rh.gs(InterfacesStrings.format_carbs, carbs)))
            else
                loopHub.postCarbs(carbs)
        }
    }

    /** Handles pump connected notification that the user entered on the Garmin device. */
    @VisibleForTesting
    fun onConnectPump(uri: URI): CharSequence {
        val minutes = getQueryParameter(uri, "disconnectMinutes", 0L).toInt()
        if (config.AAPSCLIENT) {
            refuseOnClient(rh.gs(SyncStrings.garmin_pump_not_on_client))
        } else if (minutes > 0) {
            loopHub.disconnectPump(minutes)
        } else {
            loopHub.connectPump()
        }

        val jo = JsonObject()
        jo.addProperty("connected", loopHub.isConnected)
        return jo.toString()
    }

    /**
     * A client only shows values on the watch. Carbs or a pump disconnect stored here would stay on the client and
     * never reach the master, so they are not used. The watch cannot show why, so the phone says it.
     */
    private fun refuseOnClient(text: String) {
        aapsLogger.warn(LTag.GARMIN, "not used on a client: $text")
        notificationManager.post(id = NotificationId.GARMIN_NOT_ON_CLIENT, text = text)
    }

    private fun glucoseSlopeMgDlPerMilli(glucose1: GV, glucose2: GV): Double {
        val dt = glucose2.timestamp - glucose1.timestamp
        if (dt <= 0L) return 0.0
        return (glucose2.value - glucose1.value) / dt
    }

    /** Returns glucose values in Nightscout/Xdrip format. */
    @VisibleForTesting
    fun onSgv(uri: URI): CharSequence {
        receiveHeartRate(uri)
        val count = getQueryParameter(uri, "count", 24L)
            .toInt().coerceAtMost(1000).coerceAtLeast(1)
        val briefMode = getQueryParameter(uri, "brief_mode", false)

        // Guess a start time to get [count+1] readings. This is a heuristic that only works if we get readings
        // every 5 minutes and we're not missing readings. We truncate in case we get more readings but we'll
        // get less, e.g., in case we're missing readings for the last half hour. We get one extra reading,
        // to compute the glucose delta.
        val from = clock.instant().minus(Duration.ofMinutes(5L * (count + 1)))
        val glucoseValues = loopHub.getGlucoseValues(from, false)
        val joa = JsonArray()
        for (i in 0 until count.coerceAtMost(glucoseValues.size)) {
            val jo = JsonObject()
            val glucose = glucoseValues[i]
            if (!briefMode) {
                jo.addProperty("_id", glucose.id.toString())
                jo.addProperty("device", glucose.sourceSensor.toString())
                val timestamp = Instant.ofEpochMilli(glucose.timestamp)
                jo.addProperty("deviceString", timestamp.toString())
                jo.addProperty("sysTime", timestamp.toString())
                glucose.raw?.let { raw -> jo.addProperty("unfiltered", raw) }
            }
            jo.addProperty("date", glucose.timestamp)
            jo.addProperty("sgv", glucose.value.roundToInt())
            if (i + 1 < glucoseValues.size) {
                // Compute the 5 minute delta.
                val delta = 300_000.0 * glucoseSlopeMgDlPerMilli(glucoseValues[i + 1], glucose)
                jo.addProperty("delta", BigDecimal(delta, MathContext(3, RoundingMode.HALF_UP)))
            }
            jo.addProperty("direction", glucose.trendArrow.text)
            glucose.noise?.let { n -> jo.addProperty("noise", n) }
            if (i == 0) {
                when (loopHub.glucoseUnit) {
                    GlucoseUnit.MGDL -> jo.addProperty("units_hint", "mgdl")
                    GlucoseUnit.MMOL -> jo.addProperty("units_hint", "mmol")
                }
                jo.addProperty("iob", loopHub.insulinOnboard + loopHub.insulinBasalOnboard)
                loopHub.temporaryBasal.also {
                    if (!it.isNaN()) {
                        val temporaryBasalRateInPercent = (it * 100.0).toInt()
                        jo.addProperty("tbr", temporaryBasalRateInPercent)
                    }
                }
                jo.addProperty("cob", loopHub.carbsOnboard)
            }
            joa.add(jo)
        }
        return joa.toString()
    }

    override fun getPreferenceScreenContent() = PreferenceSubScreenDef(
        key = "garmin_settings",
        title = SyncStrings.garmin,
        items = listOf(
            GarminBooleanKey.LocalHttpServer,
            GarminIntKey.LocalHttpPort,
            GarminStringKey.RequestKey,
            GarminStringKey.CommandKey,
            GarminBooleanKey.BolusFromWatch
        ),
        icon = pluginDescription.icon
    )
}
