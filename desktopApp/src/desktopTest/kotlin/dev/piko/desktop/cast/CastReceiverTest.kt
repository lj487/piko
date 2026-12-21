package dev.piko.desktop.cast

import dev.piko.desktop.ui.player.PlayerWindowSlot
import dev.piko.ui.VideoPlayerRequest
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import javax.jmdns.impl.DNSIncoming
import javax.jmdns.impl.DNSRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Assume.assumeTrue

class CastReceiverTest {
    @Test
    fun iosRemoteUsesAbsoluteTargets() {
        assertEquals(130_000L, castSeekTarget(130_000, 200_000))
        assertEquals(140_000L, castSeekTarget(140_000, 200_000))
        assertEquals(120_000L, castSeekTarget(120_000, 0))
        assertEquals(0L, castSeekTarget(-1, 90_000))
        assertEquals(90_000L, castSeekTarget(110_000, 90_000))
    }

    @Test
    fun castQueuesInItsOwnWindowAndRevokesOldPlayback() = runBlocking {
        val local = PlayerWindowSlot(VideoPlayerRequest("local", "Local", null))
        val windows = mutableListOf(local)
        val player = DesktopCastPlayer(windows, { file, position ->
            VideoPlayerRequest(file, "Cloud video", null, startMillis = position)
        }, Dispatchers.Unconfined)
        val first = player.open("file1", 10_000) {}
        val slot = assertNotNull(player.slot)
        assertEquals(listOf(local, slot), windows)
        assertEquals(10_000L, slot.request.startMillis)
        assertEquals("preparing", first["state"]?.jsonPrimitive?.content)
        val second = player.open("file2", 0) {}
        assertEquals(listOf(local, slot), windows)
        assertEquals("file2", slot.request.fileId)
        assertEquals(0L, slot.request.startMillis)
        val firstId = assertNotNull(first["playbackId"]).jsonPrimitive.content
        assertEquals("stale_playback", assertFailsWith<CastFailure> { player.control("pause", firstId, null) {} }.code)
        val secondId = assertNotNull(second["playbackId"]).jsonPrimitive.content
        player.forgetWindow()
        assertEquals("stale_playback", assertFailsWith<CastFailure> { player.control("pause", secondId, null) {} }.code)
        assertEquals("idle", player.status {}["state"]?.jsonPrimitive?.content)
    }

    @Test
    fun windowsLoopbackExchange() {
        val account = AtomicReference<Any?>(Any())
        val pairing = CastPairing(account::get)
        val player = SimulatedPlayer()
        CastHttpServer("Piko Test", "test-device", pairing, player, { account.get() != null },
            InetAddress.getByName("127.0.0.1")).use { server ->
            val client = HttpClient.newBuilder().proxy(ProxySelector.of(null)).connectTimeout(Duration.ofSeconds(3)).build()
            fun get(path: String, token: String? = null) = call(client, server.port, path, token = token)
            fun post(path: String, body: String = "{}", token: String? = null) = call(client, server.port, path, body, token)
            val info = get("info").second
            assertEquals("Piko Test", info["name"]?.jsonPrimitive?.content)
            assertEquals("test-device", info["deviceId"]?.jsonPrimitive?.content)
            assertEquals(401, get("status").first)
            assertEquals(403, call(client, server.port, "pairing/request", "{}", origin = "http://localhost").first)
            assertEquals(202, post("pairing/request").first)
            val code = assertNotNull(pairing.challenge.value).code
            assertEquals(401, post("pair", """{"code":"${if (code == "000000") "111111" else "000000"}"}""").first)
            val paired = post("pair", """{"code":"$code"}""")
            assertEquals(200, paired.first)
            val token = assertNotNull(paired.second["token"]).jsonPrimitive.content
            assertNull(pairing.challenge.value)
            assertEquals(409, post("pair", """{"code":"$code"}""").first)
            assertEquals(400, post("play", """{"fileId":"../bad","positionMillis":0}""", token).first)
            assertEquals(400, post("play", """{"fileId":"cloud_test","positionMillis":"0"}""", token).first)
            assertEquals(413, post("play", " ".repeat(4097), token).first)
            assertEquals(422, post("play", """{"fileId":"missing","positionMillis":0}""", token).first)
            val play = post("play", """{"fileId":"cloud_test","positionMillis":13500}""", token)
            assertEquals(202, play.first)
            assertEquals("preparing", play.second["state"]?.jsonPrimitive?.content)
            assertEquals("13500", get("status", token).second["positionMillis"]?.jsonPrimitive?.content)
            val id = assertNotNull(play.second["playbackId"]).jsonPrimitive.content
            val command = """{"playbackId":"$id"}"""
            assertEquals(409, post("pause", """{"playbackId":"old"}""", token).first)
            assertEquals("paused", post("pause", command, token).second["state"]?.jsonPrimitive?.content)
            assertEquals(200, post("seek", """{"playbackId":"$id","positionMillis":32000}""", token).first)
            assertEquals("32000", get("status", token).second["positionMillis"]?.jsonPrimitive?.content)
            assertEquals("playing", post("resume", command, token).second["state"]?.jsonPrimitive?.content)
            account.set(Any())
            assertEquals("session_expired", get("status", token).second["error"]?.jsonPrimitive?.content)
            account.set(null)
            assertEquals("login_required", post("pairing/request").second["error"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun pairingExpiresLocksAndReplacesGrant() {
        var now = 100_000L
        val owner = Any()
        val pairing = CastPairing({ owner }, { now })
        val first = pairing.request()
        now = first.expiresAt
        assertEquals("pairing_expired", assertFailsWith<CastFailure> { pairing.pair(first.code) }.code)
        val locked = pairing.request()
        val wrong = if (locked.code == "000000") "111111" else "000000"
        repeat(5) { assertFailsWith<CastFailure> { pairing.pair(wrong) } }
        assertEquals("pairing_locked", assertFailsWith<CastFailure> { pairing.pair(locked.code) }.code)
        now = locked.expiresAt
        val grant = pairing.pair(pairing.request().code)
        assertEquals(grant, pairing.authorize("Bearer ${grant.token}"))
        val newGrant = pairing.pair(pairing.request(local = true).code)
        assertEquals("session_expired", assertFailsWith<CastFailure> { pairing.check(grant) }.code)
        now = newGrant.expiresAt
        assertEquals("session_expired", assertFailsWith<CastFailure> { pairing.authorize("Bearer ${newGrant.token}") }.code)
    }

    @Test
    fun windowsBonjourAnnouncesLivePort() {
        assumeTrue(System.getenv("PIKO_TEST_CAST_MDNS") == "1")
        val address = castLanAddresses().first()
        val name = "Piko Test ${System.nanoTime()}"
        val deviceId = "cast-test"
        CastHttpServer(name, deviceId, CastPairing({ null }), SimulatedPlayer(), { false }, address).use { server ->
            // JmDNS binds to the interface IP on Windows. Listen at the multicast port
            // with a wildcard socket to observe the actual service announcement.
            MulticastSocket(5353).use { browser ->
                browser.joinGroup(InetSocketAddress("224.0.0.251", 5353), NetworkInterface.getByInetAddress(address))
                browser.soTimeout = 8_000
                CastDiscovery(name, deviceId, server.port).use { discovery ->
                    assertEquals(true, discovery.refresh())
                    val instance = "$name.$CAST_SERVICE_TYPE"
                    val deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos()
                    val records = mutableListOf<DNSRecord>()
                    while (System.nanoTime() < deadline) {
                        val packet = DatagramPacket(ByteArray(9000), 9000)
                        browser.receive(packet)
                        val message = DNSIncoming(packet)
                        if (message.isResponse) records += message.allAnswers
                        if (records.any { it is DNSRecord.Service && it.name.equals(instance, ignoreCase = true) } &&
                            records.any { it is DNSRecord.Pointer && it.name.equals(CAST_SERVICE_TYPE, ignoreCase = true) } &&
                            records.any { it is DNSRecord.Text && it.name.equals(instance, ignoreCase = true) }
                        ) break
                    }
                    val service = records.filterIsInstance<DNSRecord.Service>().first { it.name.equals(instance, ignoreCase = true) }
                    val txt = records.filterIsInstance<DNSRecord.Text>().first { it.name.equals(instance, ignoreCase = true) }
                    assertEquals(server.port, service.port)
                    assertEquals(deviceId, txt.getServiceInfo(false).getPropertyString("id"))
                    assertEquals("1", txt.getServiceInfo(false).getPropertyString("v"))
                    val client = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()
                    assertEquals(name, call(client, service.port, "info", address = address.hostAddress)
                        .second["name"]?.jsonPrimitive?.content)
                }
            }
        }
    }
}

private fun call(
    client: HttpClient, port: Int, path: String, body: String? = null, token: String? = null,
    origin: String? = null, address: String = "127.0.0.1",
): Pair<Int, JsonObject> {
    val request = HttpRequest.newBuilder(URI("http://$address:$port/v1/$path")).timeout(Duration.ofSeconds(5))
    token?.let { request.header("Authorization", "Bearer $it") }
    origin?.let { request.header("Origin", it) }
    if (body != null) request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
    val response = client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    return response.statusCode() to Json.parseToJsonElement(response.body()).jsonObject
}

private class SimulatedPlayer : CastPlayer {
    private var file = ""
    private var position = 0L
    private var phase = "idle"

    override suspend fun open(fileId: String, positionMillis: Long, checkSession: () -> Unit): JsonObject {
        checkSession()
        if (fileId == "missing") throw CastFailure(422, "file_unavailable")
        file = fileId
        position = positionMillis
        phase = "preparing"
        return status(checkSession)
    }

    override suspend fun status(checkSession: () -> Unit) = castJson {
        checkSession()
        put("playbackId", "playback")
        put("fileId", file)
        put("positionMillis", position)
        put("state", phase)
    }

    override suspend fun control(action: String, playbackId: String, positionMillis: Long?, checkSession: () -> Unit): JsonObject {
        checkSession()
        if (playbackId != "playback") throw CastFailure(409, "stale_playback")
        when (action) {
            "pause" -> phase = "paused"
            "seek" -> position = requireNotNull(positionMillis)
            "resume" -> phase = "playing"
        }
        return status(checkSession)
    }
}
