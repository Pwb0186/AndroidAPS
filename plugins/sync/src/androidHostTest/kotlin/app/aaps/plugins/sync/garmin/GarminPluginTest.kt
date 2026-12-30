package app.aaps.plugins.sync.garmin

import app.aaps.core.data.model.GV
import app.aaps.core.data.model.GlucoseUnit
import app.aaps.core.data.model.RM
import app.aaps.core.data.model.SourceSensor
import app.aaps.core.data.model.TrendArrow
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.sharedPreferences.KeyValueStore
import app.aaps.core.keys.BooleanNonKey
import app.aaps.core.keys.IntNonKey
import app.aaps.core.keys.StringNonKey
import app.aaps.plugins.sync.SyncStringsValues
import app.aaps.plugins.sync.garmin.keys.GarminBooleanKey
import app.aaps.plugins.sync.garmin.keys.GarminIntKey
import app.aaps.plugins.sync.garmin.keys.GarminStringKey
import app.aaps.shared.tests.TestBaseWithProfile
import app.aaps.shared.tests.generatedTextResolver
import com.google.common.truth.Truth
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mock
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.atMost
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.concurrent.locks.Condition
import kotlin.ranges.LongProgression.Companion.fromClosedRange

class GarminPluginTest : TestBaseWithProfile() {

    private lateinit var gp: GarminPlugin

    @Mock private lateinit var loopHub: LoopHub
    @Mock private lateinit var persistenceLayer: PersistenceLayer
    // Named garminSp so it can't clash with an "sp" in the test base class.
    @Mock private lateinit var garminSp: KeyValueStore
    /** Backing store for [garminSp] - GarminV2Push keeps its app registry there. */
    private val spStore = mutableMapOf<String, Any>()
    private val clock = Clock.fixed(Instant.ofEpochMilli(10_000), ZoneId.of("UTC"))

    private fun runningModeRecord(mode: RM.Mode, timestamp: Long = 0L, duration: Long = 0L) =
        RM(timestamp = timestamp, mode = mode, duration = duration)

    @BeforeEach
    fun setup() {
        whenever(garminSp.getString(any<String>(), any<String>())).thenAnswer { i ->
            spStore[i.getArgument(0)] as? String ?: i.getArgument<String>(1)
        }
        doAnswer { i -> spStore[i.getArgument(0)] = i.getArgument<String>(1); null }
            .whenever(garminSp).putString(any<String>(), any<String>())
        gp = GarminPlugin(aapsLogger, rh, preferences, garminSp, context, loopHub, persistenceLayer, config, notificationManager, mock(), mock(), mock())
        gp.clock = clock
        whenever(loopHub.currentProfileName).thenReturn("Default")
        // LoopHub is a mock, so every /get needs a running mode record to read.
        whenever(loopHub.runningMode).thenReturn(runningModeRecord(RM.Mode.CLOSED_LOOP))
        whenever(preferences.get(GarminIntKey.LocalHttpPort)).thenReturn(28890)
        whenever(preferences.get(any<IntNonKey>())).thenAnswer { i -> 0 }
        whenever(preferences.get(any<BooleanNonKey>())).thenAnswer { i -> false }
        whenever(preferences.get(any<StringNonKey>())).thenAnswer { i -> "" }
        // Not covered by the StringNonKey stub above; the plugin never gets null in real use.
        whenever(preferences.get(GarminStringKey.RequestKey)).thenReturn("")
        whenever(preferences.get(GarminStringKey.CommandKey)).thenReturn("")
    }

    @AfterEach
    fun verifyNoFurtherInteractions() {
        verify(loopHub, atMost(2)).currentProfileName
        verify(loopHub, atMost(3)).insulinOnboard
        verify(loopHub, atMost(3)).insulinBasalOnboard
        verify(loopHub, atMost(3)).temporaryBasal
        verify(loopHub, atMost(3)).carbsOnboard
        verify(loopHub, atMost(3)).lowGlucoseMark
        verify(loopHub, atMost(3)).highGlucoseMark
        verify(loopHub, atMost(3)).temporaryTarget
        verify(loopHub, atMost(3)).runningMode
        verify(loopHub, atMost(3)).pumpStatus
        verifyNoMoreInteractions(loopHub)
    }

    private val getGlucoseValuesFrom = clock.instant()
        .minus(2, ChronoUnit.HOURS)
        .minus(9, ChronoUnit.MINUTES)

    /** A free localhost port, so a fixed test port cannot clash with something already listening (e.g. another app on 28894). */
    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun createUri(params: Map<String, Any>): URI {
        return URI("http://foo?" + params.entries.joinToString(separator = "&") { (k, v) ->
            "$k=$v"
        })
    }

    private fun createHeartRate(@Suppress("SameParameterValue") heartRate: Int) = mapOf<String, Any>(
        "hr" to heartRate,
        "hrStart" to 1001L,
        "hrEnd" to 2001L,
        "device" to "Test_Device"
    )

    private fun createGlucoseValue(timestamp: Instant, value: Double = 93.0) = GV(
        id = 10 * timestamp.toEpochMilli(),
        timestamp = timestamp.toEpochMilli(), raw = 90.0, value = value,
        trendArrow = TrendArrow.FLAT, noise = 4.5,
        sourceSensor = SourceSensor.RANDOM
    )

    @Test
    fun testReceiveHeartRateMap() {
        val hr = createHeartRate(80)
        gp.receiveHeartRate(hr, false)
        verify(loopHub).storeHeartRate(
            Instant.ofEpochSecond(hr["hrStart"] as Long),
            Instant.ofEpochSecond(hr["hrEnd"] as Long),
            80,
            hr["device"] as String
        )
    }

    @Test
    fun testReceiveHeartRateUri() {
        val hr = createHeartRate(99)
        val uri = createUri(hr)
        gp.receiveHeartRate(uri)
        verify(loopHub).storeHeartRate(
            Instant.ofEpochSecond(hr["hrStart"] as Long),
            Instant.ofEpochSecond(hr["hrEnd"] as Long),
            99,
            hr["device"] as String
        )
    }

    @Test
    fun testReceiveHeartRate_UriTestIsTrue() {
        val params = createHeartRate(99).toMutableMap()
        params["test"] = true
        val uri = createUri(params)
        gp.receiveHeartRate(uri)
    }

    @Test
    fun testGetGlucoseValues_NoLast() {
        val from = getGlucoseValuesFrom
        val prev = createGlucoseValue(clock.instant().minusSeconds(310))
        whenever(loopHub.getGlucoseValues(from, true)).thenReturn(listOf(prev))
        assertArrayEquals(arrayOf(prev), gp.getGlucoseValues().toTypedArray())
        verify(loopHub).getGlucoseValues(from, true)
    }

    @Test
    fun testGetGlucoseValues_NoNewLast() {
        val from = getGlucoseValuesFrom
        val lastTimestamp = clock.instant()
        val prev = createGlucoseValue(clock.instant())
        gp.newValue = mock<Condition>()
        whenever(loopHub.getGlucoseValues(from, true)).thenReturn(listOf(prev))
        gp.onNewBloodGlucose(listOf(createGlucoseValue(lastTimestamp)))
        assertArrayEquals(arrayOf(prev), gp.getGlucoseValues().toTypedArray())

        verify(gp.newValue).signalAll()
        verify(loopHub).getGlucoseValues(from, true)
    }

    @Test
    // ": Unit": without it the last verify() made this return a value, and JUnit
    // silently skipped the test ("must not return a value").
    fun setupHttpServer_enabled(): Unit = runBlocking {
        whenever(preferences.get(GarminStringKey.RequestKey)).thenReturn("")
        whenever(preferences.get(GarminBooleanKey.LocalHttpServer)).thenReturn(true)
        val port1 = freePort()
        whenever(preferences.get(GarminIntKey.LocalHttpPort)).thenReturn(port1)
        gp.setupHttpServer(Duration.ofSeconds(10))
        val reqUri = URI("http://127.0.0.1:$port1/get")
        val resp = reqUri.toURL().openConnection() as HttpURLConnection
        assertEquals(200, resp.responseCode)

        // Change port
        val port2 = freePort()
        whenever(preferences.get(GarminIntKey.LocalHttpPort)).thenReturn(port2)
        gp.setupHttpServer(Duration.ofSeconds(10))
        val reqUri2 = URI("http://127.0.0.1:$port2/get")
        val resp2 = reqUri2.toURL().openConnection() as HttpURLConnection
        assertEquals(200, resp2.responseCode)

        whenever(preferences.get(GarminBooleanKey.LocalHttpServer)).thenReturn(false)
        gp.setupHttpServer(Duration.ofSeconds(10))
        assertThrows(ConnectException::class.java) {
            (reqUri2.toURL().openConnection() as HttpURLConnection).responseCode
        }
        gp.onStop()

        verify(loopHub, times(2)).getGlucoseValues(anyOrNull(), eq(true))
        verify(loopHub, times(2)).insulinOnboard
        verify(loopHub, times(2)).temporaryBasal
        verify(loopHub, times(2)).isConnected
        verify(loopHub, times(2)).glucoseUnit
        verify(loopHub, times(2)).lowGlucoseMark
        verify(loopHub, times(2)).highGlucoseMark
    }

    @Test
    fun setupHttpServer_disabled() {
        val port = freePort()
        whenever(preferences.get(GarminIntKey.LocalHttpPort)).thenReturn(port)
        gp.setupHttpServer(Duration.ofSeconds(10))
        val reqUri = URI("http://127.0.0.1:$port/get")
        assertThrows(ConnectException::class.java) {
            (reqUri.toURL().openConnection() as HttpURLConnection).responseCode
        }
    }

    @Test
    fun requestHandler_NoKey() {
        whenever(preferences.get(GarminStringKey.RequestKey)).thenReturn("")
        val uri = createUri(emptyMap())
        val handler = gp.requestHandler({ u: URI -> assertEquals(uri, u); "OK" })
        assertEquals(
            HttpURLConnection.HTTP_OK to "OK",
            handler(mock<SocketAddress>(), uri, null)
        )
    }

    @Test
    fun requestHandler_KeyProvided() {
        whenever(preferences.get(GarminStringKey.RequestKey)).thenReturn("")
        val uri = createUri(mapOf("key" to "foo"))
        val handler = gp.requestHandler({ u: URI -> assertEquals(uri, u); "OK" })
        assertEquals(
            HttpURLConnection.HTTP_OK to "OK",
            handler(mock<SocketAddress>(), uri, null)
        )
    }

    @Test
    fun requestHandler_KeyRequiredAndProvided() {
        whenever(preferences.get(GarminStringKey.CommandKey)).thenReturn("12345678")
        val uri = createUri(mapOf("key" to "12345678"))
        val handler = gp.requestHandler({ u: URI -> assertEquals(uri, u); "OK" }, keyRequired = true)
        assertEquals(
            HttpURLConnection.HTTP_OK to "OK",
            handler(mock<SocketAddress>(), uri, null)
        )
    }

    @Test
    fun requestHandler_KeyRequired_WrongOrMissingKey() {
        whenever(preferences.get(GarminStringKey.CommandKey)).thenReturn("12345678")
        val handler = gp.requestHandler({ "OK" }, keyRequired = true)
        assertEquals(HttpURLConnection.HTTP_UNAUTHORIZED to "{}", handler(mock<SocketAddress>(), createUri(emptyMap()), null))
        assertEquals(HttpURLConnection.HTTP_UNAUTHORIZED to "{}", handler(mock<SocketAddress>(), createUri(mapOf("key" to "bar")), null))
    }

    @Test
    fun requestHandler_KeyRequired_NoKeySet_Refused() {
        whenever(preferences.get(GarminStringKey.CommandKey)).thenReturn("")
        val handler = gp.requestHandler({ "OK" }, keyRequired = true)
        assertEquals(HttpURLConnection.HTTP_FORBIDDEN to "{}", handler(mock<SocketAddress>(), createUri(emptyMap()), null))
    }

    @Test
    fun requestHandler_KeyRequired_ShortCommandKey_Refused() {
        whenever(preferences.get(GarminStringKey.CommandKey)).thenReturn("1234567")
        val handler = gp.requestHandler({ "OK" }, keyRequired = true)
        assertEquals(HttpURLConnection.HTTP_FORBIDDEN to "{}", handler(mock<SocketAddress>(), createUri(mapOf("key" to "1234567")), null))
    }

    @Test
    fun requestHandler_KeyRequired_AapsKeyDoesNotOpenCommands() {
        // The AAPS key is pushed to every watch app, so it must never work for commands.
        whenever(preferences.get(GarminStringKey.RequestKey)).thenReturn("aapskey123")
        whenever(preferences.get(GarminStringKey.CommandKey)).thenReturn("12345678")
        val handler = gp.requestHandler({ "OK" }, keyRequired = true)
        assertEquals(HttpURLConnection.HTTP_UNAUTHORIZED to "{}", handler(mock<SocketAddress>(), createUri(mapOf("key" to "aapskey123")), null))
    }

    @Test
    fun requestHandler_WrongKeys_LockAllCommands_ButStop() {
        whenever(preferences.get(GarminStringKey.CommandKey)).thenReturn("12345678")
        val command = gp.requestHandler({ "OK" }, keyRequired = true)
        val stop = gp.requestHandler({ "STOP" }, keyRequired = true, allowWhileLocked = true)
        val wrong = createUri(mapOf("key" to "guess"))
        val right = createUri(mapOf("key" to "12345678"))
        repeat(GarminKeyGuard.MAX_FAILURES - 1) {
            assertEquals(HttpURLConnection.HTTP_UNAUTHORIZED to "{}", command(mock<SocketAddress>(), wrong, null))
        }
        assertEquals(GarminPlugin.HTTP_TOO_MANY_REQUESTS to "{}", command(mock<SocketAddress>(), wrong, null))
        // Locked: also the right key is refused, but stop still works with it.
        assertEquals(GarminPlugin.HTTP_TOO_MANY_REQUESTS to "{}", command(mock<SocketAddress>(), right, null))
        assertEquals(HttpURLConnection.HTTP_OK to "STOP", stop(mock<SocketAddress>(), right, null))
        assertEquals(GarminPlugin.HTTP_TOO_MANY_REQUESTS to "{}", stop(mock<SocketAddress>(), wrong, null))
        gp.clock = Clock.offset(clock, Duration.ofMillis(GarminKeyGuard.LOCKOUT_MS + 1))
        assertEquals(HttpURLConnection.HTTP_OK to "OK", command(mock<SocketAddress>(), right, null))
    }

    @Test
    fun requestHandler_Open_KeySetButNotSent() {
        // Reading needs no key, also when a key is set.
        whenever(preferences.get(GarminStringKey.RequestKey)).thenReturn("foo")
        val handler = gp.requestHandler({ "OK" })
        assertEquals(HttpURLConnection.HTTP_OK to "OK", handler(mock<SocketAddress>(), createUri(emptyMap()), null))
        assertEquals(HttpURLConnection.HTTP_OK to "OK", handler(mock<SocketAddress>(), createUri(mapOf("key" to "bar")), null))
    }

    @Test
    fun setupHttpServer_CommandsNeedKey(): Unit = runBlocking {
        // Only the AAPS key is set and sent: every command must still be refused.
        whenever(preferences.get(GarminStringKey.RequestKey)).thenReturn("aapskey123")
        whenever(preferences.get(GarminBooleanKey.LocalHttpServer)).thenReturn(true)
        val port = freePort()
        whenever(preferences.get(GarminIntKey.LocalHttpPort)).thenReturn(port)
        gp.setupHttpServer(Duration.ofSeconds(10))
        val commands = listOf(
            "/carbs?carbs=10", "/connect?disconnectMinutes=30", "/tt/prepare?preset=activity", "/tt/commit?id=1",
            "/wizard/prepare?carbs=10", "/qw/list", "/qw/prepare?guid=a", "/treatment/prepare?carbs=10", "/bolus/commit?id=1", "/bolus/discard?id=1", "/bolus/stop",
            "/scene/list", "/scene/prepare?id=a", "/scene/commit?id=1", "/scene/stop", "/status"
        )
        for (path in commands) {
            val sep = if (path.contains('?')) '&' else '?'
            val resp = URI("http://127.0.0.1:$port$path${sep}key=aapskey123").toURL().openConnection() as HttpURLConnection
            assertEquals(HttpURLConnection.HTTP_FORBIDDEN, resp.responseCode, path)
        }
        gp.onStop()
    }

    @Test
    fun onConnectDevice() {
        gp.garminMessengerField = mock<GarminMessenger>()
        whenever(preferences.get(GarminStringKey.RequestKey)).thenReturn("foo")
        val device = GarminDevice(mock(), 1, "Edge")
        gp.onConnectDevice(device)

        val captor = ArgumentCaptor.forClass(Any::class.java)
        verify(gp.garminMessenger).sendMessage(eq(device), captor.capture() ?: "")
        @Suppress("UNCHECKED_CAST")
        val r = captor.value as Map<String, Any>
        assertEquals("foo", r["key"])
        assertEquals("glucose", r["command"])
        assertEquals("D", r["profile"])
        assertEquals("", r["encodedGlucose"])
        assertEquals(0.0, r["remainingInsulin"])
        assertEquals("mmoll", r["glucoseUnit"])
        assertEquals(0.0, r["temporaryBasalRate"])
        assertEquals(false, r["connected"])
        assertEquals(clock.instant().epochSecond, r["timestamp"])
        verify(loopHub).getGlucoseValues(getGlucoseValuesFrom, true)
        verify(loopHub).insulinOnboard
        verify(loopHub).temporaryBasal
        verify(loopHub).isConnected
        verify(loopHub).glucoseUnit
    }

    @Test
    fun testOnGetBloodGlucose() {
        whenever(loopHub.isConnected).thenReturn(true)
        whenever(loopHub.insulinOnboard).thenReturn(3.14)
        whenever(loopHub.insulinBasalOnboard).thenReturn(2.71)
        whenever(loopHub.temporaryBasal).thenReturn(0.8)
        whenever(loopHub.lowGlucoseMark).thenReturn(70.0)
        whenever(loopHub.highGlucoseMark).thenReturn(130.0)
        val from = getGlucoseValuesFrom
        whenever(loopHub.getGlucoseValues(from, true)).thenReturn(
            listOf(createGlucoseValue(Instant.ofEpochSecond(1_000)))
        )
        val hr = createHeartRate(99)
        val uri = createUri(hr)
        val result = gp.onGetBloodGlucose(uri)
        assertEquals(
            """{"encodedGlucose":"0A+6AQ==",""" +
                """"remainingInsulin":3.14,"remainingBasalInsulin":2.71,"carbsOnBoard":0.0,""" +
                """"lowGlucoseMark":70,"highGlucoseMark":130,""" +
                """"glucoseUnit":"mmoll","temporaryBasalRate":0.8,""" +
                """"temporaryTargetActive":false,"connected":true,"runningMode":"CLOSED_LOOP",""" +
                """"timestamp":10,"profile":"D"}""",
            result.toString()
        )
        verify(loopHub).getGlucoseValues(from, true)
        verify(loopHub).insulinOnboard
        verify(loopHub).temporaryBasal
        verify(loopHub).isConnected
        verify(loopHub).glucoseUnit
        verify(loopHub).lowGlucoseMark
        verify(loopHub).highGlucoseMark
        verify(loopHub).storeHeartRate(
            Instant.ofEpochSecond(hr["hrStart"] as Long),
            Instant.ofEpochSecond(hr["hrEnd"] as Long),
            99,
            hr["device"] as String
        )
    }

    @Test
    fun testOnGetBloodGlucose_PumpStatus() {
        whenever(loopHub.temporaryBasal).thenReturn(Double.NaN)
        whenever(loopHub.getGlucoseValues(getGlucoseValuesFrom, true)).thenReturn(
            listOf(createGlucoseValue(Instant.ofEpochSecond(1_000)))
        )
        whenever(loopHub.pumpStatus).thenReturn(
            PumpStatus(reservoir = 17.6, reservoirLevel = 1, cannulaChange = Instant.ofEpochSecond(5),
                       cannulaWarnHours = 48, cannulaCritHours = 72)
        )
        val result = gp.onGetBloodGlucose(createUri(emptyMap())).toString()
        Truth.assertThat(result).contains(
            """"reservoir":18,"reservoirLevel":1,"cannulaChangeSec":5,"cannulaWarnH":48,"cannulaCritH":72"""
        )
        verify(loopHub).getGlucoseValues(getGlucoseValuesFrom, true)
        verify(loopHub).isConnected
        verify(loopHub).glucoseUnit
    }

    @Test
    fun testOnGetBloodGlucose_PumpStatusUnknownReservoir() {
        whenever(loopHub.temporaryBasal).thenReturn(Double.NaN)
        whenever(loopHub.getGlucoseValues(getGlucoseValuesFrom, true)).thenReturn(emptyList())
        whenever(loopHub.pumpStatus).thenReturn(
            PumpStatus(reservoir = null, reservoirLevel = 0, cannulaChange = null,
                       cannulaWarnHours = 48, cannulaCritHours = 72)
        )
        val result = gp.onGetBloodGlucose(createUri(emptyMap())).toString()
        Truth.assertThat(result).contains(""""reservoirLevel":0,"cannulaWarnH":48""")
        Truth.assertThat(result).doesNotContain(""""reservoir":""")
        Truth.assertThat(result).doesNotContain("cannulaChangeSec")
        verify(loopHub).getGlucoseValues(getGlucoseValuesFrom, true)
        verify(loopHub).isConnected
        verify(loopHub).glucoseUnit
    }

    @Test
    fun testOnGetBloodGlucose_Wait() {
        whenever(loopHub.isConnected).thenReturn(true)
        whenever(loopHub.insulinOnboard).thenReturn(3.14)
        whenever(loopHub.temporaryBasal).thenReturn(0.8)
        whenever(loopHub.glucoseUnit).thenReturn(GlucoseUnit.MMOL)
        val from = getGlucoseValuesFrom
        whenever(loopHub.getGlucoseValues(from, true)).thenReturn(
            listOf(createGlucoseValue(clock.instant().minusSeconds(330)))
        )
        val params = createHeartRate(99).toMutableMap()
        params["wait"] = 10
        val uri = createUri(params)
        gp.newValue = mock<Condition>()
        val result = gp.onGetBloodGlucose(uri)
        assertEquals(
            """{"encodedGlucose":"/wS6AQ==",""" +
                """"remainingInsulin":3.14,"remainingBasalInsulin":0.0,"carbsOnBoard":0.0,""" +
                """"glucoseUnit":"mmoll","temporaryBasalRate":0.8,""" +
                """"temporaryTargetActive":false,"connected":true,"runningMode":"CLOSED_LOOP",""" +
                """"timestamp":10,"profile":"D"}""",
            result.toString()
        )
        verify(gp.newValue).awaitNanos(anyLong())
        verify(loopHub, times(2)).getGlucoseValues(from, true)
        verify(loopHub).insulinOnboard
        verify(loopHub).temporaryBasal
        verify(loopHub).isConnected
        verify(loopHub).glucoseUnit
        verify(loopHub).lowGlucoseMark
        verify(loopHub).highGlucoseMark
        verify(loopHub).storeHeartRate(
            Instant.ofEpochSecond(params["hrStart"] as Long),
            Instant.ofEpochSecond(params["hrEnd"] as Long),
            99,
            params["device"] as String
        )
    }

    @Test
    fun testOnPostCarbs_switchOff_refused() {
        val uri = createUri(mapOf("carbs" to "12"))
        assertEquals("", gp.onPostCarbs(uri))
        verify(loopHub, never()).postCarbs(any())
    }

    @Test
    fun testOnPostCarbs() {
        whenever(preferences.get(GarminBooleanKey.BolusFromWatch)).thenReturn(true)
        val uri = createUri(mapOf("carbs" to "12"))
        assertEquals("", gp.onPostCarbs(uri))
        verify(loopHub).postCarbs(12)
    }

    @Test
    fun testOnConnectPump_Disconnect() {
        val uri = createUri(mapOf("disconnectMinutes" to "20"))
        whenever(loopHub.isConnected).thenReturn(false)
        assertEquals("{\"connected\":false}", gp.onConnectPump(uri))
        verify(loopHub).disconnectPump(20)
        verify(loopHub).isConnected
    }

    @Test
    fun testOnConnectPump_Connect() {
        val uri = createUri(mapOf("disconnectMinutes" to "0"))
        whenever(loopHub.isConnected).thenReturn(true)
        assertEquals("{\"connected\":true}", gp.onConnectPump(uri))
        verify(loopHub).connectPump()
        verify(loopHub).isConnected
    }

    // A client only shows values. Carbs or a pump disconnect stored there would never reach the master, and the watch
    // cannot show why, so the phone says it.
    private fun clientPlugin(): GarminPlugin {
        whenever(config.AAPSCLIENT).thenReturn(true)
        val text = generatedTextResolver("sync" to SyncStringsValues::textOf)
        return GarminPlugin(aapsLogger, text, preferences, garminSp, context, loopHub, persistenceLayer, config, notificationManager, mock(), mock(), mock())
    }

    private fun postedNotice(): String {
        val captor = argumentCaptor<String>()
        verify(notificationManager).post(eq(NotificationId.GARMIN_NOT_ON_CLIENT), captor.capture(), any(), any<Int>(), anyOrNull(), any(), anyOrNull())
        return captor.firstValue
    }

    @Test
    fun testOnPostCarbs_OnClient() {
        whenever(preferences.get(GarminBooleanKey.BolusFromWatch)).thenReturn(true)
        val uri = createUri(mapOf("carbs" to "12"))
        assertEquals("", clientPlugin().onPostCarbs(uri))
        assertEquals("The Garmin watch sent 12 g of carbs. This phone is a client, so they were not entered. Enter them in AAPS.", postedNotice())
    }

    @Test
    fun testOnConnectPump_DisconnectOnClient() {
        val uri = createUri(mapOf("disconnectMinutes" to "20"))
        whenever(loopHub.isConnected).thenReturn(true)
        assertEquals("{\"connected\":true}", clientPlugin().onConnectPump(uri))
        verify(loopHub).isConnected
        assertEquals(
            "The Garmin watch asked to connect or disconnect the pump. This phone is a client, so nothing was changed. Do it in AAPS.",
            postedNotice()
        )
    }

    @Test
    fun onSgv_NoGlucose() {
        whenever(loopHub.glucoseUnit).thenReturn(GlucoseUnit.MMOL)
        whenever(loopHub.getGlucoseValues(any(), eq(false))).thenReturn(emptyList())
        assertEquals("[]", gp.onSgv(createUri(mapOf())))
        verify(loopHub).getGlucoseValues(clock.instant().minusSeconds(25L * 300L), false)
    }

    @Test
    fun onSgv_NoDelta() {
        whenever(loopHub.glucoseUnit).thenReturn(GlucoseUnit.MMOL)
        whenever(loopHub.insulinOnboard).thenReturn(2.7)
        whenever(loopHub.insulinBasalOnboard).thenReturn(2.5)
        whenever(loopHub.temporaryBasal).thenReturn(0.8)
        whenever(loopHub.carbsOnboard).thenReturn(10.7)
        whenever(loopHub.getGlucoseValues(any(), eq(false))).thenReturn(
            listOf(
                createGlucoseValue(
                    clock.instant().minusSeconds(100L), 99.3
                )
            )
        )
        assertEquals(
            """[{"_id":"-900000","device":"RANDOM","deviceString":"1969-12-31T23:58:30Z","sysTime":"1969-12-31T23:58:30Z","unfiltered":90.0,"date":-90000,"sgv":99,"direction":"Flat","noise":4.5,"units_hint":"mmol","iob":5.2,"tbr":80,"cob":10.7}]""",
            gp.onSgv(createUri(mapOf()))
        )
        verify(loopHub).getGlucoseValues(clock.instant().minusSeconds(25L * 300L), false)
        verify(loopHub).glucoseUnit
    }

    @Test
    fun onSgv() {
        whenever(loopHub.glucoseUnit).thenReturn(GlucoseUnit.MMOL)
        whenever(loopHub.insulinOnboard).thenReturn(2.7)
        whenever(loopHub.insulinBasalOnboard).thenReturn(2.5)
        whenever(loopHub.temporaryBasal).thenReturn(0.8)
        whenever(loopHub.carbsOnboard).thenReturn(10.7)
        whenever(loopHub.getGlucoseValues(any(), eq(false))).thenAnswer { i ->
            val from = i.getArgument<Instant>(0)
            fromClosedRange(from.toEpochMilli(), clock.instant().toEpochMilli(), 300_000L)
                .map(Instant::ofEpochMilli)
                .mapIndexed { idx, ts -> createGlucoseValue(ts, 100.0 + (10 * idx)) }.reversed()
        }
        assertEquals(
            """[{"_id":"100000","device":"RANDOM","deviceString":"1970-01-01T00:00:10Z","sysTime":"1970-01-01T00:00:10Z","unfiltered":90.0,"date":10000,"sgv":120,"delta":10,"direction":"Flat","noise":4.5,"units_hint":"mmol","iob":5.2,"tbr":80,"cob":10.7}]""",
            gp.onSgv(createUri(mapOf("count" to "1")))
        )
        verify(loopHub).getGlucoseValues(
            clock.instant().minusSeconds(600L), false
        )


        assertEquals(
            """[{"_id":"100000","device":"RANDOM","deviceString":"1970-01-01T00:00:10Z","sysTime":"1970-01-01T00:00:10Z","unfiltered":90.0,"date":10000,"sgv":130,"delta":10,"direction":"Flat","noise":4.5,"units_hint":"mmol","iob":5.2,"tbr":80,"cob":10.7},""" +
                """{"_id":"-2900000","device":"RANDOM","deviceString":"1969-12-31T23:55:10Z","sysTime":"1969-12-31T23:55:10Z","unfiltered":90.0,"date":-290000,"sgv":120,"delta":10,"direction":"Flat","noise":4.5}]""",
            gp.onSgv(createUri(mapOf("count" to "2")))
        )
        verify(loopHub).getGlucoseValues(
            clock.instant().minusSeconds(900L), false
        )

        assertEquals(
            """[{"date":10000,"sgv":130,"delta":10,"direction":"Flat","noise":4.5,"units_hint":"mmol","iob":5.2,"tbr":80,"cob":10.7},""" +
                """{"date":-290000,"sgv":120,"delta":10,"direction":"Flat","noise":4.5}]""",
            gp.onSgv(createUri(mapOf("count" to "2", "brief_mode" to "true")))
        )
        verify(loopHub, times(2)).getGlucoseValues(
            clock.instant().minusSeconds(900L), false
        )

        verify(loopHub, atLeastOnce()).glucoseUnit
    }

    // ---- Push-to-pull (V2) -------------------------------------------------------

    private val appId = "0123456789ABCDEF0123456789ABCDEF"
    private fun v2Message(key: String = "") = mapOf<String, Any>("key" to key, "command" to "updateWatch")

    /** The loopHub reads of one onGetBloodGlucose() call that the tests don't check one by one. */
    private fun verifyGetBloodGlucoseReads() {
        verify(loopHub).getGlucoseValues(any(), eq(true))
        verify(loopHub).isConnected
        verify(loopHub).glucoseUnit
    }

    @Test
    fun requestHandler_KeyPercentEncoded() {
        // The key must be decoded exactly once; GarminQueryTest covers "+" and "%".
        whenever(preferences.get(GarminStringKey.CommandKey)).thenReturn("12345678")
        val uri = URI("http://foo?key=%31%32345678")
        val handler = gp.requestHandler({ "OK" }, keyRequired = true)
        assertEquals(HttpURLConnection.HTTP_OK to "OK", handler(mock<SocketAddress>(), uri, null))
    }

    @Test
    fun onGetBloodGlucose_RegistersV2App() {
        whenever(loopHub.carbsOnboard).thenReturn(5.0)
        val result = gp.onGetBloodGlucose(createUri(mapOf("appId" to appId.lowercase())))
        assertEquals(setOf(appId), gp.garminV2Push.getActiveV2AppIds())
        Truth.assertThat(result.toString()).contains(""""carbsOnBoard":5.0""")
        // The plugin was never started (onStart), so the /get must not start a messenger.
        assertNull(gp.garminMessengerField)
        verifyGetBloodGlucoseReads()
    }

    @Test
    fun onGetBloodGlucose_MalformedAppIdIgnored() {
        whenever(loopHub.carbsOnboard).thenReturn(5.0)
        gp.onGetBloodGlucose(createUri(mapOf("appId" to "not-an-app-id")))
        assertEquals(emptySet<String>(), gp.garminV2Push.getActiveV2AppIds())
        verifyGetBloodGlucoseReads()
    }

    @Test
    fun onNewBloodGlucose_PushesToActiveApp() {
        val messenger = mock<GarminMessenger>()
        gp.garminMessengerField = messenger
        gp.garminV2Push.registerOrTouchDynamicApp(appId)
        gp.onNewBloodGlucose(listOf(createGlucoseValue(clock.instant())))
        verify(messenger).sendMessage(eq(v2Message()), eq(setOf(appId)))

        // Same BG again: no second push.
        gp.onNewBloodGlucose(listOf(createGlucoseValue(clock.instant())))
        verify(messenger, times(1)).sendMessage(eq(v2Message()), eq(setOf(appId)))
    }

    @Test
    fun onNewBloodGlucose_NoActiveApp() {
        val messenger = mock<GarminMessenger>()
        gp.garminMessengerField = messenger
        gp.onNewBloodGlucose(listOf(createGlucoseValue(clock.instant())))
        verifyNoInteractions(messenger)
    }

    @Test
    fun onNewBloodGlucose_PluginStopped_NoNewMessenger() {
        // A push that is still under way when the plugin stops must not start a new
        // messenger: onStop has disposed the old one, and nothing would dispose this one.
        // The plugin here was never started, which looks the same to the push.
        gp.garminV2Push.registerOrTouchDynamicApp(appId)
        gp.onNewBloodGlucose(listOf(createGlucoseValue(clock.instant())))
        assertNull(gp.garminMessengerField)
    }

    @Test
    fun onNewBloodGlucose_AppOutsidePushWindow() {
        val messenger = mock<GarminMessenger>()
        gp.garminMessengerField = messenger
        gp.garminV2Push.registerOrTouchDynamicApp(appId)
        // Last /get 16 min ago - the window is 15 min.
        gp.clock = Clock.offset(clock, Duration.ofMinutes(16))
        gp.onNewBloodGlucose(listOf(createGlucoseValue(gp.clock.instant())))
        verifyNoInteractions(messenger)
    }

    @Test
    fun onLoopDataChanged_PushesThrottled() {
        val messenger = mock<GarminMessenger>()
        gp.garminMessengerField = messenger
        gp.garminV2Push.registerOrTouchDynamicApp(appId)

        gp.onNewBloodGlucose(listOf(createGlucoseValue(clock.instant())))  // BG push
        gp.onLoopDataChanged()                             // < 3 s later: throttled
        verify(messenger, times(1)).sendMessage(eq(v2Message()), eq(setOf(appId)))

        gp.clock = Clock.offset(clock, Duration.ofSeconds(4))
        gp.onLoopDataChanged()                             // 4 s later: sent
        verify(messenger, times(2)).sendMessage(eq(v2Message()), eq(setOf(appId)))
    }

    @Test
    fun onGetBloodGlucose_CobMissing_FieldLeftOut() {
        // Without COB the field is left out, so the watch keeps its last value
        // instead of showing 0 g. Serving a push app does not push.
        val messenger = mock<GarminMessenger>()
        gp.garminMessengerField = messenger
        whenever(loopHub.carbsOnboard).thenReturn(null)

        val result = gp.onGetBloodGlucose(createUri(mapOf("appId" to appId)))
        Truth.assertThat(result.toString()).doesNotContain("carbsOnBoard")
        verifyNoInteractions(messenger)
        verify(loopHub).carbsOnboard
        verifyGetBloodGlucoseReads()
    }

    @Test
    fun onGetBloodGlucose_RunningModeWithoutEnd() {
        // A permanent mode has no end, so only the mode name is sent. The old flag is gone.
        val result = gp.onGetBloodGlucose(createUri(mapOf("appId" to appId))).toString()
        Truth.assertThat(result).contains(""""runningMode":"CLOSED_LOOP""")
        Truth.assertThat(result).doesNotContain("runningModeEnd")
        Truth.assertThat(result).doesNotContain("loopEnabled")
        verify(loopHub).runningMode
        verifyGetBloodGlucoseReads()
    }

    @Test
    fun onGetBloodGlucose_RunningModeEndInEpochSeconds() {
        // 5000 s start + 1800 s duration; the end is sent in seconds like the other timestamps.
        whenever(loopHub.runningMode).thenReturn(
            runningModeRecord(RM.Mode.DISCONNECTED_PUMP, timestamp = 5_000_000L, duration = 1_800_000L)
        )
        val result = gp.onGetBloodGlucose(createUri(mapOf("appId" to appId))).toString()
        Truth.assertThat(result).contains(""""runningMode":"DISCONNECTED_PUMP","runningModeEnd":6800""")
        Truth.assertThat(result).doesNotContain("loopEnabled")
        verify(loopHub).runningMode
        verifyGetBloodGlucoseReads()
    }

    @Test
    fun onGetBloodGlucose_OpenEndedModeHasNoEnd() {
        // A pump suspend is stored with Int.MAX_VALUE minutes; Wear treats it as open-ended and so do we.
        whenever(loopHub.runningMode).thenReturn(
            runningModeRecord(RM.Mode.SUSPENDED_BY_PUMP, timestamp = 5_000_000L, duration = Int.MAX_VALUE * 60_000L)
        )
        val result = gp.onGetBloodGlucose(createUri(mapOf("appId" to appId))).toString()
        Truth.assertThat(result).contains(""""runningMode":"SUSPENDED_BY_PUMP""")
        Truth.assertThat(result).doesNotContain("runningModeEnd")
        verify(loopHub).runningMode
        verifyGetBloodGlucoseReads()
    }

    @Test
    fun maskKey() {
        assertEquals("/get?appId=A&key=***&trig=push", GarminPlugin.maskKey("/get?appId=A&key=000369&trig=push"))
        assertEquals("/get?key=***", GarminPlugin.maskKey("/get?key=a%2Bb"))
        // An empty key stays visible - it shows that no key is set.
        assertEquals("/get?appId=A&key=&trig=push", GarminPlugin.maskKey("/get?appId=A&key=&trig=push"))
        // Only the "key" parameter, not one that ends with "key".
        assertEquals("/get?appkey=x&key=***", GarminPlugin.maskKey("/get?appkey=x&key=y"))
    }

    @Test
    fun receiveHeartRate_NoHeartRateInRequest() {
        // A /get without hr/hrStart/hrEnd (most of them) stores nothing.
        gp.receiveHeartRate(createUri(mapOf("appId" to appId, "trig" to "push")))
        verify(loopHub, never()).storeHeartRate(any(), any(), any(), anyOrNull())
    }
}
