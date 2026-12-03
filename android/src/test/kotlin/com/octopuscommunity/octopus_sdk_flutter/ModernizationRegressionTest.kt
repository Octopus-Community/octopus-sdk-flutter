package com.octopuscommunity.octopus_sdk_flutter

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import com.octopuscommunity.sdk.InternalOctopusApi
import com.octopuscommunity.sdk.OctopusLifecycle
import com.octopuscommunity.sdk.OctopusSDK
import com.octopuscommunity.sdk.domain.model.ClientUser
import com.octopuscommunity.sdk.domain.model.Resource
import com.octopuscommunity.sdk.domain.model.SyncFollowGroupAction
import com.octopuscommunity.sdk.domain.network.OctopusResult
import com.octopuscommunity.sdk.domain.repository.ConnectionRepository.ConnectionState
import com.octopuscommunity.sdk.domain.repository.GroupRepository
import com.octopuscommunity.sdk.domain.usecase.ConnectUseCase
import com.octopuscommunity.sdk.domain.usecase.DisconnectUseCase
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.dsl.module
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** Exercises the real channel handlers against fake native collaborators; never connects. */
@OptIn(ExperimentalCoroutinesApi::class, InternalOctopusApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ModernizationRegressionTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var plugin: OctopusSDKFlutterPlugin
    private lateinit var pluginJob: Job
    private lateinit var context: Context
    private var wasInitialised = false
    private var previousContainer: OctopusLifecycle.Container? = null
    private val nativeContainer: MutableStateFlow<OctopusLifecycle.Container?> by lazy {
        val field = OctopusLifecycle::class.java.getDeclaredField("mutableContainer")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        field.get(OctopusLifecycle) as MutableStateFlow<OctopusLifecycle.Container?>
    }
    private val connect = Mockito.mock(ConnectUseCase::class.java)
    private val disconnect = Mockito.mock(DisconnectUseCase::class.java)
    private val groups = Mockito.mock(GroupRepository::class.java)
    private val testModule = module {
        single { connect }
        single { disconnect }
        single { groups }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        context = RuntimeEnvironment.getApplication()
        context.cacheDir.listFiles()?.filter { it.name.startsWith("octopus_image") }?.forEach { it.delete() }
        plugin = OctopusSDKFlutterPlugin()
        plugin.onListen(null, Mockito.mock(EventChannel.EventSink::class.java))
        pluginJob = (OctopusSDKFlutterPlugin::class.java.getDeclaredField("scope").apply {
            isAccessible = true
        }.get(plugin) as CoroutineScope).coroutineContext[Job]!!
        // Keep tests compatible with the base revision: no production-only test constructor.
        OctopusSDKFlutterPlugin::class.java.getDeclaredField("context").apply {
            isAccessible = true
            set(plugin, context)
        }
        wasInitialised = OctopusSDK.isInitialised
        previousContainer = nativeContainer.value
        OctopusSDK.koin.loadModules(listOf(testModule))
        OctopusSDK.isInitialisedFlow.value = true
        ShadowLog.clear()
    }

    @After
    fun tearDown() {
        pluginJob.cancel()
        OctopusEventEmitter.setEventSink(null)
        plugin.bridgeTokenDeferreds.values.forEach { it.cancel() }
        plugin.bridgeTokenDeferreds.clear()
        nativeContainer.value = previousContainer
        OctopusSDK.isInitialisedFlow.value = wasInitialised
        OctopusSDK.koin.unloadModules(listOf(testModule))
        Dispatchers.resetMain()
    }

    // The native SDK logs graph-construction failures and returns normally. Force
    // one without creating a real graph, contacting a server or reading credentials.
    private fun refuseNativeStartup() {
        OctopusSDK.isInitialisedFlow.value = false
        val brokenContext = Mockito.mock(Context::class.java)
        Mockito.`when`(brokenContext.applicationContext).thenThrow(IllegalStateException("unavailable context"))
        OctopusSDKFlutterPlugin::class.java.getDeclaredField("context").apply {
            isAccessible = true
            set(plugin, brokenContext)
        }
    }

    private fun requestLifecycle(method: String): MethodChannel.Result {
        val result = result()
        plugin.onMethodCall(MethodCall(method, mapOf("apiKey" to "test-key", "wrapperVersion" to "test")), result)
        return result
    }

    private fun publishNativeContainer() {
        nativeContainer.value = Mockito.mock(OctopusLifecycle.Container::class.java)
    }

    @Test
    fun initializationDoesNotReportSuccessAfterNativeRefusal() = runTest(dispatcher) {
        refuseNativeStartup()
        val result = requestLifecycle("initialize")
        advanceUntilIdle()
        Mockito.verify(result).error(Mockito.eq("INITIALIZATION_ERROR"), Mockito.anyString(), Mockito.isNull())
        Mockito.verifyNoMoreInteractions(result)
    }

    @Test
    fun initializationWaitsForDeferredNativeReadiness() = runTest(dispatcher) {
        refuseNativeStartup()
        val result = requestLifecycle("initialize")
        runCurrent()
        Mockito.verifyNoInteractions(result)
        OctopusSDK.isInitialisedFlow.value = true
        runCurrent()
        Mockito.verifyNoInteractions(result)
        // Model a graph published asynchronously after the previous one retires.
        publishNativeContainer()
        runCurrent()
        Mockito.verify(result).success(null)
        Mockito.verifyNoMoreInteractions(result)
    }

    @Test
    fun switchDoesNotReportSuccessAfterNativeRefusal() = runTest(dispatcher) {
        refuseNativeStartup()
        val result = requestLifecycle("switchCommunity")
        advanceUntilIdle()
        Mockito.verify(result).error(Mockito.eq("SWITCH_COMMUNITY_ERROR"), Mockito.anyString(), Mockito.isNull())
        Mockito.verifyNoMoreInteractions(result)
    }

    @Test
    fun nativeRestartPublishesReadinessToBothEngines() = runTest(dispatcher) {
        val other = OctopusSDKFlutterPlugin()
        val sinks = listOf(plugin, other).map { engine ->
            val sink = Mockito.mock(EventChannel.EventSink::class.java)
            engine.onListen(null, sink)
            val observe = engine.javaClass.getDeclaredMethod("startIsInitialisedCollection")
            observe.isAccessible = true
            observe.invoke(engine)
            sink
        }
        runCurrent()
        plugin.onMethodCall(MethodCall("stop", null), result())
        runCurrent()
        sinks.forEach { Mockito.clearInvocations(it) }
        publishNativeContainer()
        OctopusSDK.isInitialisedFlow.value = true
        runCurrent()
        sinks.forEach {
            Mockito.verify(it).success(mapOf("event" to "isInitialisedChanged", "isInitialised" to true))
        }
        val otherScope = other.javaClass.getDeclaredField("scope").apply { isAccessible = true }
        (otherScope.get(other) as CoroutineScope).coroutineContext[Job]?.cancel()
    }

    @Test
    fun initializationAcceptsAGraphInitializedByTheNativeHost() = runTest(dispatcher) {
        refuseNativeStartup()
        publishNativeContainer()
        OctopusSDK.isInitialisedFlow.value = true
        val sink = Mockito.mock(EventChannel.EventSink::class.java)
        plugin.onListen(null, sink)
        Mockito.clearInvocations(sink)
        val signer = OctopusSDKFlutterPlugin.bridgeTokenSessionId
        val result = requestLifecycle("initialize")
        runCurrent()

        Mockito.verify(result).success(null)
        Mockito.verifyNoMoreInteractions(result)
        Mockito.verify(sink).success(mapOf("event" to "isInitialisedChanged", "isInitialised" to true))
        assertEquals(signer, OctopusSDKFlutterPlugin.bridgeTokenSessionId)
        publishNativeContainer()
        assertFalse(signer == OctopusSDKFlutterPlugin.bridgeTokenSessionId)
    }

    @Test
    fun stopCancelsPendingInitializationWithOneErrorReply() = runTest(dispatcher) {
        refuseNativeStartup()
        val starting = requestLifecycle("initialize")
        runCurrent()
        Mockito.verifyNoInteractions(starting)
        val stopped = requestLifecycle("stop")
        advanceUntilIdle()

        Mockito.verify(stopped).success(null)
        Mockito.verify(starting).error(Mockito.eq("INITIALIZATION_ERROR"), Mockito.anyString(), Mockito.isNull())
        Mockito.verifyNoMoreInteractions(starting, stopped)
    }

    @Test
    fun eventPayloadIsDeliveredWithoutLoggingUserData() {
        val sink = Mockito.mock(EventChannel.EventSink::class.java)
        OctopusEventEmitter.setEventSink(sink)
        val data = mapOf(
            "clientUserId" to "private-user-id",
            "nickname" to "private-nickname",
            "bio" to "private-bio",
            "entitlements" to listOf("private-entitlement"),
            "url" to "https://example.com/private-path",
        )
        OctopusSDKFlutterPlugin.sendEvent("profileModified", data)
        Mockito.verify(sink).success(mapOf("event" to "profileModified") + data)
        val logs = ShadowLog.getLogs().joinToString { it.msg }
        assertFalse(logs.contains("private-"), "Event data leaked into native logs")
    }

    @Test
    fun connectUserDoesNotLogProfileData() = runTest(dispatcher) {
        Mockito.`when`(connect.invoke(anyUser(), anyTokenProvider())).thenReturn(
            OctopusResult.Success(ConnectUseCase.Result(ConnectionState.NotConnected, null, null))
        )
        val result = result()
        plugin.onMethodCall(connectCall(), result)
        awaitPluginCalls()
        Mockito.verify(result).success(mapOf("type" to "success"))
        assertFalse(ShadowLog.getLogs().any { it.msg.contains("private-") })
    }

    @Test
    fun syncFollowGroupsSkipsMalformedEntriesAndKeepsValidActions() = runTest(dispatcher) {
        var received: List<SyncFollowGroupAction>? = null
        Mockito.`when`(groups.syncFollowGroups(Mockito.anyList())).thenAnswer {
            received = it.getArgument(0)
            OctopusResult.Success(emptyList<Any>())
        }
        val result = result()
        val valid = mapOf("groupId" to "group-a", "followed" to false, "actionDateMs" to 1234L)
        plugin.onMethodCall(MethodCall("syncFollowGroups", mapOf("actions" to listOf(
            valid, valid + ("groupId" to 3), valid + ("followed" to "yes"),
            valid + ("actionDateMs" to "yesterday"), emptyMap<String, Any>(), valid,
        ))), result)
        advanceUntilIdle()
        assertEquals(listOf("group-a", "group-a"), received?.map { it.groupId })
        assertEquals(listOf(false, false), received?.map { it.followed })
        assertEquals(listOf(1234L, 1234L), received?.map { it.actionDate.time })
        Mockito.verify(result).success(emptyList<Any>())
        Mockito.verifyNoMoreInteractions(result)
    }

    // Like iOS (`as? [[String: Any]]`), a batch holding a non-map entry is rejected whole.
    @Test
    fun syncFollowGroupsRejectsBatchesWithNonMapEntries() {
        val valid = mapOf("groupId" to "group-a", "followed" to false, "actionDateMs" to 1234L)
        for (actions in listOf(listOf(valid, null), listOf(valid, "invalid"), listOf(valid + (7 to "invalid key")))) {
            val result = result()
            plugin.onMethodCall(MethodCall("syncFollowGroups", mapOf("actions" to actions)), result)
            Mockito.verify(result).error("other", "actions list is required", null)
            Mockito.verifyNoMoreInteractions(result)
        }
        Mockito.verifyNoInteractions(groups)
    }

    // Like iOS, only a genuinely empty list skips the native call; a nonempty
    // batch with no valid action still reaches it so native errors surface.
    @Test
    fun syncFollowGroupsWithOnlyMalformedEntriesStillCallsNative() = runTest(dispatcher) {
        var received: List<SyncFollowGroupAction>? = null
        Mockito.`when`(groups.syncFollowGroups(Mockito.anyList())).thenAnswer {
            received = it.getArgument(0)
            OctopusResult.Success(emptyList<Any>())
        }
        val result = result()
        plugin.onMethodCall(MethodCall("syncFollowGroups", mapOf("actions" to listOf(
            emptyMap<String, Any>(), mapOf("groupId" to 3),
        ))), result)
        advanceUntilIdle()
        assertEquals(emptyList(), received)
        Mockito.verify(result).success(emptyList<Any>())
    }

    @Test
    fun syncFollowGroupsWithEmptyListReturnsEmptyWithoutNativeCall() {
        val result = result()
        plugin.onMethodCall(MethodCall("syncFollowGroups", mapOf("actions" to emptyList<Any>())), result)
        Mockito.verify(result).success(emptyList<Any>())
        Mockito.verifyNoInteractions(groups)
    }

    @Test
    fun syncFollowGroupsBeforeInitializeReturnsNotConnected() {
        OctopusSDK.isInitialisedFlow.value = false
        val result = result()
        plugin.onMethodCall(MethodCall("syncFollowGroups", mapOf("actions" to emptyList<Any>())), result)
        Mockito.verify(result).error("not_connected", "Call initialize() and connectUser() first", null)
        Mockito.verifyNoMoreInteractions(result)
        Mockito.verifyNoInteractions(groups)
    }

    @Test
    fun syncFollowGroupsRequiresAnActionsList() {
        for (arguments in listOf(null, emptyMap<String, Any>(), mapOf("actions" to "invalid"))) {
            val result = result()
            plugin.onMethodCall(MethodCall("syncFollowGroups", arguments), result)
            Mockito.verify(result).error("other", "actions list is required", null)
            Mockito.verifyNoMoreInteractions(result)
        }
        Mockito.verifyNoInteractions(groups)
    }

    @Test
    fun logoutCancelsParkedAndFutureCallsFromTheSameSigner() = runTest(dispatcher) {
        val sessionId = OctopusSDKFlutterPlugin.bridgeTokenSessionId
        val pending = async { runCatching { plugin.requestBridgeToken("editor", "first", sessionId) } }
        runCurrent()
        assertEquals(1, plugin.bridgeTokenDeferreds.size)
        plugin.onMethodCall(MethodCall("disconnectUser", null), result())
        runCurrent()
        assertTrue(pending.isCompleted)
        assertTrue(pending.await().exceptionOrNull() is IllegalStateException)
        assertFalse(pending.await().exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertTrue(plugin.bridgeTokenDeferreds.isEmpty())
        val stale = async { runCatching { plugin.requestBridgeToken("editor", "later", sessionId) } }
        runCurrent()
        assertTrue(stale.isCompleted)
        assertEquals(pending.await().exceptionOrNull()?.javaClass, stale.await().exceptionOrNull()?.javaClass)
        assertTrue(plugin.bridgeTokenDeferreds.isEmpty())
    }

    @Test
    fun bridgeTokenTimesOutWithNoTokenAndRemovesPendingRequest() = runTest(dispatcher) {
        val sink = Mockito.mock(EventChannel.EventSink::class.java)
        plugin.onListen(null, sink)
        val pending = async { plugin.requestBridgeToken("editor", "first", OctopusSDKFlutterPlugin.bridgeTokenSessionId) }
        runCurrent()
        val expiredId = plugin.bridgeTokenDeferreds.keys.single()
        advanceTimeBy(59_999)
        assertFalse(pending.isCompleted)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(pending.isCompleted, "Bridge token request remains parked after 60 seconds")
        assertEquals(null, pending.await())
        assertTrue(plugin.bridgeTokenDeferreds.isEmpty())

        val next = async { plugin.requestBridgeToken("editor", "next", OctopusSDKFlutterPlugin.bridgeTokenSessionId) }
        runCurrent()
        val currentId = plugin.bridgeTokenDeferreds.keys.single()
        plugin.onMethodCall(MethodCall("provideBridgeToken", mapOf("requestId" to expiredId, "token" to "late")), result())
        runCurrent()
        assertFalse(next.isCompleted, "A late signature completed the next request")
        Mockito.verify(sink).success(mapOf("event" to "bridgeTokenRequest", "requestId" to "editor",
            "replyId" to currentId, "fingerprint" to "next"))
        val other = OctopusSDKFlutterPlugin()
        other.onListen(null, Mockito.mock(EventChannel.EventSink::class.java))
        other.onMethodCall(MethodCall("provideBridgeToken", mapOf("requestId" to currentId, "token" to "foreign")), result())
        runCurrent()
        assertFalse(next.isCompleted)
        plugin.onMethodCall(MethodCall("provideBridgeToken", mapOf("requestId" to currentId, "token" to "current")), result())
        runCurrent()
        assertEquals("current", next.await())
    }

    @Test
    fun bridgeTokenPreservesExplicitNullAndSuccessfulReplies() = runTest(dispatcher) {
        for (token in listOf(null, "signed-reply")) {
            val pending = async { plugin.requestBridgeToken("reply", "fingerprint", OctopusSDKFlutterPlugin.bridgeTokenSessionId) }
            runCurrent()
            val id = plugin.bridgeTokenDeferreds.keys.single()
            plugin.onMethodCall(MethodCall("provideBridgeToken", mapOf("requestId" to id, "token" to token)), result())
            runCurrent()
            assertEquals(token, pending.await())
            assertTrue(plugin.bridgeTokenDeferreds.isEmpty())
        }
        val pending = async { plugin.requestBridgeToken("cancel", "fingerprint", OctopusSDKFlutterPlugin.bridgeTokenSessionId) }
        runCurrent()
        pending.cancel()
        runCurrent()
        assertTrue(plugin.bridgeTokenDeferreds.isEmpty())
    }

    @Test
    fun avatarFileExistsDuringConnectAndIsDeletedAfterSuccess() = runTest(dispatcher) {
        var consumed: File? = null
        Mockito.`when`(connect.invoke(anyUser(), anyTokenProvider())).thenAnswer {
            val picture = it.getArgument<ClientUser>(0).profile?.picture as Resource.Local
            consumed = File(picture.uri.path!!)
            assertTrue(consumed!!.readBytes().isNotEmpty(), "Avatar deleted before the SDK consumed it")
            OctopusResult.Success(ConnectUseCase.Result(ConnectionState.NotConnected, null, null))
        }
        val result = result()
        plugin.onMethodCall(connectCall(png()), result)
        awaitPluginCalls()
        Mockito.verify(result).success(mapOf("type" to "success"))
        assertFalse(consumed!!.exists(), "Consumed avatar remains in cache")
    }

    @Test
    fun avatarFileIsDeletedWhenConnectThrows() = runTest(dispatcher) {
        Mockito.`when`(connect.invoke(anyUser(), anyTokenProvider())).thenThrow(IllegalStateException("fake refusal"))
        val result = result()
        plugin.onMethodCall(connectCall(png()), result)
        awaitPluginCalls()
        Mockito.verify(result).error("CONNECT_ERROR", "fake refusal", null)
        assertTrue(context.cacheDir.listFiles()!!.none { it.name.startsWith("octopus_image") })
    }

    @Test
    fun logoutReleasesParkedTokenRequestsAndRetiresTheProvider() = runTest(dispatcher) {
        lateinit var provider: suspend () -> String
        Mockito.`when`(connect.invoke(anyUser(), anyTokenProvider())).thenAnswer { call ->
            provider = call.getArgument(1)
            OctopusResult.Success(ConnectUseCase.Result(ConnectionState.NotConnected, null, null))
        }
        plugin.onMethodCall(connectCall(), result())
        awaitPluginCalls()
        val ownerSink = Mockito.mock(EventChannel.EventSink::class.java)
        var requestId: String? = null
        Mockito.doAnswer { call ->
            val event = call.getArgument<Map<String, Any?>>(0)
            if (event["event"] == "clientUserTokenRequest") requestId = event["requestId"] as String
            null
        }.`when`(ownerSink).success(Mockito.any())
        plugin.onListen(null, ownerSink)
        val other = OctopusSDKFlutterPlugin()
        val otherSink = Mockito.mock(EventChannel.EventSink::class.java)
        other.onListen(null, otherSink)
        val signed = async { provider() }
        runCurrent()
        val reply = MethodCall("provideClientUserToken", mapOf("requestId" to requireNotNull(requestId), "token" to "signed"))
        Mockito.verify(otherSink, Mockito.times(1)).success(Mockito.any()) // initial readiness only
        other.onMethodCall(reply, result())
        runCurrent()
        assertFalse(signed.isCompleted)
        plugin.onMethodCall(reply, result())
        assertEquals("signed", signed.await())

        val parked = async { provider() }
        runCurrent()
        assertFalse(parked.isCompleted)

        plugin.onMethodCall(MethodCall("disconnectUser", null), result())
        runCurrent()
        assertTrue(parked.isCompleted, "Logout should release the signer before its timeout")
        assertEquals("", parked.await())
        val retired = async { provider() }
        runCurrent()
        assertTrue(retired.isCompleted)
        assertEquals("", retired.await())
    }

    @Test
    fun logoutWaitsForAnExchangeAlreadyInsideTheSdk() = runTest(dispatcher) {
        val enteredExchange = CompletableDeferred<Unit>()
        lateinit var finishExchange: () -> Unit
        Mockito.`when`(connect.invoke(anyUser(), anyTokenProvider())).thenAnswer { call ->
            @Suppress("UNCHECKED_CAST")
            val continuation = call.rawArguments.last() as Continuation<OctopusResult.Success<ConnectUseCase.Result>>
            finishExchange = {
                continuation.resume(OctopusResult.Success(ConnectUseCase.Result(ConnectionState.NotConnected, null, null)))
            }
            enteredExchange.complete(Unit)
            COROUTINE_SUSPENDED
        }
        val login = result()
        plugin.onMethodCall(connectCall(), login)
        enteredExchange.await()

        val logout = result()
        plugin.onMethodCall(MethodCall("disconnectUser", null), logout)
        runCurrent()
        try {
            Mockito.verifyNoInteractions(disconnect, logout)
        } finally {
            finishExchange()
            awaitPluginCalls()
        }
        Mockito.verify(login).success(mapOf("type" to "success"))
        Mockito.verify(logout).success(null)
    }

    @Test
    fun disconnectDeletesOldPluginAvatarsAndPreservesHostFiles() = runTest(dispatcher) {
        val old = File.createTempFile("octopus_image", ".png", context.cacheDir).apply { writeText("old avatar") }
        val unrelated = File(context.cacheDir, "host-avatar.png").apply { writeText("keep") }
        val similar = File(context.cacheDir, "octopus_image-host.png").apply { writeText("keep") }
        val result = result()
        plugin.onMethodCall(MethodCall("disconnectUser", null), result)
        awaitPluginCalls()
        Mockito.verify(result).success(null)
        assertFalse(old.exists(), "Old plugin avatar survives disconnect")
        assertTrue(unrelated.exists())
        assertTrue(similar.exists())
        unrelated.delete()
        similar.delete()
    }

    // advanceUntilIdle only drains the test dispatcher. Joining the plugin's jobs
    // also waits for real Dispatchers.IO work, including the finally cleanup.
    private suspend fun awaitPluginCalls() {
        pluginJob.children.toList().joinAll()
    }

    // Mockito's Java matchers return null; supply a dummy after registering the matcher
    // so Kotlin's non-null parameter check does not fail before reaching the mock.
    private fun anyUser(): ClientUser = Mockito.any(ClientUser::class.java) ?: ClientUser("", null)
    private fun anyTokenProvider(): suspend () -> String = Mockito.any<suspend () -> String>() ?: { "" }

    private fun result() = Mockito.mock(MethodChannel.Result::class.java)

    private fun connectCall(picture: String? = null) = MethodCall("connectUser", mapOf(
        "userId" to "private-user-id", "providerId" to "fake-provider", "nickname" to "private-nickname",
        "bio" to "private-bio", "picture" to picture,
    ))

    private fun png(): String {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}
