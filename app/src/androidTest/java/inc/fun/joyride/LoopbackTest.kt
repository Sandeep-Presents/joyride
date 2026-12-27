package inc.`fun`.joyride.skydive

import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.webrtc.*
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Synthetic pixels only. Exercises the packaged engine, codec and peer on the actual phone. */
class LoopbackTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val received = Channel<String>(8)
    private fun DataChannel.listen(open: CompletableDeferred<Unit>, receive: (String) -> Unit) {
        registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previous: Long) {}
            override fun onStateChange() { if (state() == DataChannel.State.OPEN) open.complete(Unit) }
            override fun onMessage(buffer: DataChannel.Buffer) = receive(Charsets.UTF_8.decode(buffer.data).toString())
        })
    }
    private fun DataChannel.text(value: String) {
        check(send(DataChannel.Buffer(ByteBuffer.wrap(value.toByteArray()), false)))
    }

    @Test fun startupErrorsCrossTheEmbeddedBridge(): Unit = runBlocking {
        checkStartupError("access_denied", SkydiveCalls.Outcome.ACCESS_DENIED)
        checkStartupError("rate_limit_exceeded", SkydiveCalls.Outcome.LIMITED)
        checkStartupError("input_size_limit_exceeded", SkydiveCalls.Outcome.FAILED)
    }

    private suspend fun checkStartupError(code: String, expected: SkydiveCalls.Outcome) {
        val outcome = CompletableDeferred<SkydiveCalls.Outcome>()
        val calls = SkydiveCalls(context, {}, { fail("Unexpected session") },
            { outcome.complete(it) }) { _, _, _ -> fail("Unexpected input") }
        try {
            calls.post("start", JSONObject().put("id", "test").put("task", ""))
            calls.post("event", """{"type":"error","error":{"code":"$code"}}""")
            assertEquals(expected, withTimeout(5000) { outcome.await() })
        } finally {
            calls.close()
        }
    }

    @Test fun webRtcAndCommands(): Unit = runBlocking {
        val started = SystemClock.elapsedRealtime()
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
        val egl = EglBase.create()
        val stamp = CompletableDeferred<Long>()
        val decoded = CompletableDeferred<Unit>()
        val epoch = java.util.concurrent.atomic.AtomicLong(7)
        val sizes = Channel<Pair<Int, Int>>(Channel.CONFLATED)
        val pictures = Channel<Pair<Long,Long>>(Channel.CONFLATED)
        val rates = InstrumentationRegistry.getArguments().getString("motion")?.split(",")?.map { it.toInt() }.orEmpty()
        val probe = if (rates.isNotEmpty()) MotionProbe() else null
        val ready = CompletableDeferred<Unit>()
        val sent = Channel<String>(8)
        val calls = SkydiveCalls(context, { sent.trySend(it) }, { ready.complete(Unit) },
            { ready.completeExceptionally(IllegalStateException("Protocol closed")) }) { method, p, ack ->
            when (method) {
                "type_text", "skydive_label" -> received.trySend(p.getString("text"))
                "skydive_ink" -> received.trySend(if (p.optBoolean("clear")) "clear" else p.getJSONArray("xy").toString())
            }
            ack(true)
        }
        val encoder = SkydiveVideo(egl.eglBaseContext, epoch::get, { window, time, w, h ->
            calls.post("frame", JSONObject().put("frame_id", time).put("input_video_capture_ntp_ms", time)
                .put("width", w).put("height", h).put("input_window", window))
            pictures.trySend(window to time)
            stamp.complete(time)
        }, { stamp.completeExceptionally(IllegalStateException("Encoder failed")) })
        assertTrue("No hardware encoder", encoder.supportedCodecs.isNotEmpty())
        val factory = PeerConnectionFactory.builder().setVideoEncoderFactory(encoder)
            .setVideoDecoderFactory(HardwareVideoDecoderFactory(egl.eglBaseContext)).createPeerConnectionFactory()
        val observer = PeerEvents()
        val receiver = object : PeerEvents() {
            override fun onTrack(transceiver: RtpTransceiver) {
                (transceiver.receiver.track() as? VideoTrack)?.addSink {
                    sizes.trySend(it.rotatedWidth to it.rotatedHeight)
                    if (!decoded.complete(Unit)) probe?.received(it)
                }
            }
        }
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        }
        val a = factory.createPeerConnection(config, observer)!!
        val b = factory.createPeerConnection(config, receiver)!!
        listOf(a,b).forEach { it.setAudioPlayout(false); it.setAudioRecording(false) }
        val source = factory.createVideoSource(true)
        val track = factory.createVideoTrack("screen", source)
        a.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY))
        val sender = a.addTransceiver(track, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)).sender
        SkydiveVideo.configure(sender)
        val init = DataChannel.Init().apply { negotiated = true; id = 0 }
        val client = a.createDataChannel("", init)
        val server = b.createDataChannel("", init)
        val opened = CompletableDeferred<Unit>()
        val messages = Channel<String>(8)
        client.listen(CompletableDeferred()) { calls.post("event", it) }
        server.listen(opened) { messages.trySend(it) }
        try {
            withTimeout(15000L + rates.size * 12000L) {
                val offer = Description().also { a.createOffer(it, MediaConstraints()) }.await()!!
                Description().also { a.setLocalDescription(it, offer) }.await()
                observer.gathered.await()
                Description().also { b.setRemoteDescription(it, a.localDescription) }.await()
                val answer = Description().also { b.createAnswer(it, MediaConstraints()) }.await()!!
                Description().also { b.setLocalDescription(it, answer) }.await()
                receiver.gathered.await()
                calls.post("start", JSONObject().put("id","demo").put("task","type").put("ink",true))
                Description().also { a.setRemoteDescription(it, b.localDescription) }.await()
                opened.await()
                Log.i("Joyride", "Test channel open")
                server.text("""{"type":"session.created","session":{"id":"demo"}}""")
                client.text(sent.receive())
                val request = JSONObject(messages.receive())
                assertEquals("input.text.append", request.getString("type"))
                server.text(JSONObject().put("type","input.accepted").put("delivery","inference_transport")
                    .put("client_event_id",request.getString("event_id")).toString())
                ready.await()
                Log.i("Joyride", "Test typed handshake complete")
                source.capturerObserver.onCapturerStarted(true)
                val frames = launch {
                    while (isActive && !decoded.isCompleted) {
                        val frame = VideoFrame(JavaI420Buffer.allocate(540,1212),0,System.nanoTime())
                        source.capturerObserver.onFrameCaptured(frame)
                        frame.release()
                        delay(67)
                    }
                }
                val time = stamp.await()
                Log.i("Joyride", "Test encoded picture")
                decoded.await()
                frames.cancelAndJoin()
                val first = SystemClock.elapsedRealtime()
                server.text("""{"type":"computer.label.updated","label":"Hello","input_video_capture_ntp_ms":$time}""")
                assertEquals("Hello", received.receive())
                server.text("""{"type":"computer.commands","batch_seq":0,"updates":[{"op":"ready","command_id":"stroke","input_video_capture_ntp_ms":$time,"command":{"type":"computer.ink","tool":"pen","points":["12,123","18,200"],"size":4,"color":"blue"}},{"op":"ready","command_id":"clear","input_video_capture_ntp_ms":$time,"command":{"type":"computer.annotations.clear"}}]}""")
                assertEquals("[12,123,18,200]", received.receive())
                client.text(sent.receive())
                assertEquals("succeeded", JSONObject(messages.receive()).getJSONArray("results").getJSONObject(0).getString("status"))
                assertEquals("clear", received.receive())
                client.text(sent.receive())
                assertEquals("succeeded", JSONObject(messages.receive()).getJSONArray("results").getJSONObject(0).getString("status"))
                val command = """{"type":"computer.commands","batch_seq":1,"updates":[{"op":"ready","command_id":"1","input_video_capture_ntp_ms":$time,"command":{"type":"computer.text","text":"Café 🚀\nhello"}}]}"""
                server.text(command)
                assertEquals("Café 🚀\nhello", received.receive())
                client.text(sent.receive())
                val result = JSONObject(messages.receive()).getJSONArray("results").getJSONObject(0)
                assertEquals("succeeded", result.getString("status"))
                Log.i("Joyride", "Test first decode ${first-started} ms, command round trip ${SystemClock.elapsedRealtime()-first} ms")
                server.text(command.replace("\"1\"","\"2\"").replace("seq\":1", "seq\":2"))
                client.text(sent.receive())
                assertEquals("skipped", JSONObject(messages.receive()).getJSONArray("results").getJSONObject(0).getString("status"))
                if (probe == null) for ((w,h) in listOf(1212 to 540, 540 to 1212)) {
                    calls.post("interrupt")
                    val window = epoch.incrementAndGet()
                    source.adaptOutputFormat(w, h, SkydiveVideo.MAX_FPS)
                    val feed = launch {
                        while (isActive) {
                            val frame = VideoFrame(JavaI420Buffer.allocate(w,h), 0, System.nanoTime())
                            source.capturerObserver.onFrameCaptured(frame)
                            frame.release()
                            delay(67)
                        }
                    }
                    while (sizes.receive() != (w to h)) continue
                    feed.cancelAndJoin()
                    var picture = pictures.receive()
                    while (picture.first != window) picture = pictures.receive()
                    server.text("""{"type":"computer.label.updated","label":"Rotated","input_video_capture_ntp_ms":${picture.second}}""")
                    assertEquals("Rotated", received.receive())
                }
                probe?.run(egl.eglBaseContext, a, source, rates)
            }
        } finally {
            calls.close()
            client.unregisterObserver()
            server.unregisterObserver()
            client.dispose()
            server.dispose()
            a.dispose()
            b.dispose()
            source.capturerObserver.onCapturerStopped()
            track.dispose()
            source.dispose()
            factory.dispose()
            egl.release()
        }
    }

    @Test fun staticTextureKeepaliveRecoversAfterVoiceStopAndBlocksEpochJump(): Unit = runBlocking {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
        val egl = EglBase.create()
        val epoch = AtomicLong(7)
        val resizeEpoch = AtomicLong(0)
        val active = AtomicBoolean(true)
        val epochs = CaptureEpochs()
        val decodedCount = AtomicLong(0)
        val pictures = Channel<Pair<Long, Long>>(Channel.UNLIMITED)
        val ready = CompletableDeferred<Unit>()
        val sent = Channel<String>(16)
        val labels = Channel<String>(8)
        val calls = SkydiveCalls(context, { sent.trySend(it) }, { ready.complete(Unit) },
            { ready.completeExceptionally(IllegalStateException("Protocol closed")) }) { method, p, ack ->
            if (method == "type_text" || method == "skydive_label") labels.trySend(p.getString("text"))
            ack(true)
        }
        val encoder = SkydiveVideo(egl.eglBaseContext, epoch::get, { window, time, w, h ->
            if (window == epoch.get() && window >= 0) {
                calls.post("frame", JSONObject().put("frame_id", time).put("input_video_capture_ntp_ms", time)
                    .put("width", w).put("height", h).put("input_window", window))
                pictures.trySend(window to time)
            }
        }, { ready.completeExceptionally(IllegalStateException("Encoder failed")) }, epochs)
        assertTrue("No hardware encoder", encoder.supportedCodecs.isNotEmpty())
        val factory = PeerConnectionFactory.builder().setVideoEncoderFactory(encoder)
            .setVideoDecoderFactory(HardwareVideoDecoderFactory(egl.eglBaseContext)).createPeerConnectionFactory()
        val observer = PeerEvents()
        val receiver = object : PeerEvents() {
            override fun onTrack(transceiver: RtpTransceiver) {
                (transceiver.receiver.track() as? VideoTrack)?.addSink { decodedCount.incrementAndGet() }
            }
        }
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        }
        val a = factory.createPeerConnection(config, observer)!!
        val b = factory.createPeerConnection(config, receiver)!!
        listOf(a, b).forEach { it.setAudioPlayout(false); it.setAudioRecording(false) }
        val source = factory.createVideoSource(true)
        source.adaptOutputFormat(540, 1212, SkydiveVideo.MAX_FPS)
        val track = factory.createVideoTrack("screen", source)
        a.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY))
        val sender = a.addTransceiver(track, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)).sender
        SkydiveVideo.configure(sender)
        val init = DataChannel.Init().apply { negotiated = true; id = 0 }
        val client = a.createDataChannel("", init)
        val server = b.createDataChannel("", init)
        val opened = CompletableDeferred<Unit>()
        val messages = Channel<String>(16)
        client.listen(CompletableDeferred()) { calls.post("event", it) }
        server.listen(opened) { messages.trySend(it) }
        val helper = SurfaceTextureHelper.create("StaticKeepalive", egl.eglBaseContext)
        helper.setTextureSize(540, 1212)
        val surface = Surface(helper.surfaceTexture)
        val gate = IdleCaptureGate(
            helper = helper,
            sink = source.capturerObserver,
            epochs = epochs,
            generation = epoch::get,
            isActive = active::get,
            resizeEpoch = resizeEpoch::get,
            isResizing = { false },
            expectedSize = { 540 to 1212 },
            intervalMs = 400L
        )
        source.setVideoProcessor(gate.processor)
        fun drawOnce(color: Int) {
            val canvas = surface.lockHardwareCanvas()
            try { canvas.drawColor(color) } finally { surface.unlockCanvasAndPost(canvas) }
        }
        try {
            withTimeout(20_000L) {
                val offer = Description().also { a.createOffer(it, MediaConstraints()) }.await()!!
                Description().also { a.setLocalDescription(it, offer) }.await()
                observer.gathered.await()
                Description().also { b.setRemoteDescription(it, a.localDescription) }.await()
                val answer = Description().also { b.createAnswer(it, MediaConstraints()) }.await()!!
                Description().also { b.setLocalDescription(it, answer) }.await()
                receiver.gathered.await()
                calls.post("start", JSONObject().put("id", "voice").put("task", "").put("ink", true))
                Description().also { a.setRemoteDescription(it, b.localDescription) }.await()
                opened.await()
                server.text("""{"type":"session.created","session":{"id":"voice"}}""")
                ready.await()
                gate.onCapturerStarted(true)
                helper.startListening { gate.onFrameCaptured(it) }

                // Draw one static frame; never redraw while testing voice-stop recovery.
                drawOnce(Color.BLUE)
                val (w1, t1) = pictures.receive()
                assertEquals(7L, w1)
                while (decodedCount.get() < 1) delay(25)

                // Voice turn 1: command on t1 succeeds, then computer.stop clears pictures.
                server.text("""{"type":"computer.commands","batch_seq":0,"updates":[{"op":"ready","command_id":"c1","input_video_capture_ntp_ms":$t1,"command":{"type":"computer.text","text":"first"}}]}""")
                assertEquals("first", labels.receive())
                client.text(sent.receive())
                assertEquals("succeeded", JSONObject(messages.receive()).getJSONArray("results").getJSONObject(0).getString("status"))

                server.text("""{"type":"computer.commands","batch_seq":1,"updates":[{"op":"ready","command_id":"s1","command":{"type":"computer.stop"}}]}""")
                client.text(sent.receive())
                assertEquals("succeeded", JSONObject(messages.receive()).getJSONArray("results").getJSONObject(0).getString("status"))

                // Stale timestamp t1 is rejected after voice stop.
                server.text("""{"type":"computer.commands","batch_seq":2,"updates":[{"op":"ready","command_id":"stale","input_video_capture_ntp_ms":$t1,"command":{"type":"computer.text","text":"stale"}}]}""")
                client.text(sent.receive())
                val staleResult = JSONObject(messages.receive()).getJSONArray("results").getJSONObject(0)
                assertEquals("skipped", staleResult.getString("status"))
                assertEquals("stale_context", staleResult.getString("code"))

                // Drain any pre-stop frames so t2 is guaranteed to be a post-stop keepalive frame.
                while (pictures.tryReceive().isSuccess) continue
                val (w2, t2) = pictures.receive()
                assertEquals(7L, w2)
                assertTrue(t2 > t1)
                server.text("""{"type":"computer.commands","batch_seq":3,"updates":[{"op":"ready","command_id":"c2","input_video_capture_ntp_ms":$t2,"command":{"type":"computer.text","text":"second"}}]}""")
                assertEquals("second", labels.receive())
                client.text(sent.receive())
                assertEquals("succeeded", JSONObject(messages.receive()).getJSONArray("results").getJSONObject(0).getString("status"))

                // Generation change 7 -> 8 without a new draw must NOT re-emit old pixels under generation 8.
                epoch.set(8L)
                calls.post("interrupt")
                while (pictures.tryReceive().isSuccess) continue
                delay(1_100L)
                while (true) {
                    val p = pictures.tryReceive().getOrNull() ?: break
                    assertNotEquals("Old pixels must not be re-authorized under new generation", 8L, p.first)
                }

                // Transition through blocked (-1) -> 9 without drawing also produces no generation 9 picture.
                epoch.set(-1L)
                delay(200L)
                epoch.set(9L)
                delay(1_100L)
                while (true) {
                    val p = pictures.tryReceive().getOrNull() ?: break
                    assertNotEquals("Blocked transition must not emit old pixels", 9L, p.first)
                }

                // A genuine new draw while at generation 9 resumes delivery cleanly.
                drawOnce(Color.GREEN)
                var recovered = pictures.receive()
                while (recovered.first != 9L) recovered = pictures.receive()
                assertEquals(9L, recovered.first)
            }
        } finally {
            active.set(false)
            gate.stop()
            helper.stopListening()
            source.setVideoProcessor(null)
            gate.onCapturerStopped()
            surface.release()
            helper.dispose()
            calls.close()
            client.unregisterObserver()
            server.unregisterObserver()
            client.dispose()
            server.dispose()
            a.dispose()
            b.dispose()
            epochs.clear()
            track.dispose()
            source.dispose()
            factory.dispose()
            egl.release()
        }
    }
}
