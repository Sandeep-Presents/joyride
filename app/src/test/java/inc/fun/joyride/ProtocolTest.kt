package inc.`fun`.joyride.skydive

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import org.json.JSONObject

class ProtocolTest {
    @Test fun rotationPreservesCaptureBudgetAndEvenDimensions() {
        assertEquals(540 to 1212, SkydiveVideo.captureSize(1080, 2426))
        assertEquals(1212 to 540, SkydiveVideo.captureSize(2426, 1080))
        assertEquals(540 to 540, SkydiveVideo.captureSize(1080, 1080))
    }

    @Test fun signalingRecognizesOnlyExplicitUsageLimits() {
        fun limited(status: Int, body: String) =
            SkydiveSignaling.Status(status, body.byteInputStream()).usageLimited()
        assertTrue(limited(429, """{"error":{"type":"usage_limit_reached"}}"""))
        assertTrue(limited(400, """{"code":"rate_limit_exceeded"}"""))
        assertFalse(limited(429, """{"error":{"code":"input_size_limit_exceeded"}}"""))
        assertFalse(limited(429, """{"message":"rate_limit_exceeded"}"""))
        assertFalse(limited(429, "Too many requests"))
        assertFalse(limited(403, """{"code":"rate_limit_exceeded"}"""))
        assertFalse(SkydiveSignaling.Status(429, null).usageLimited())
    }

    @Test fun accessDenialIsSeparateFromLoginAndTransportErrors() {
        fun denied(code: Int, detail: String = "") =
            SkydiveSignaling.Status(code, detail.byteInputStream()).accessDenied()
        assertTrue(denied(403))
        assertTrue(denied(400, "skydive_not_enabled"))
        assertTrue(denied(400, "Your account does not have access"))
        assertTrue(denied(400, "You don't have access to Skydive"))
        assertFalse(denied(401))
        assertFalse(denied(429))
        assertFalse(denied(400, "invalid access token"))
        assertFalse(denied(400, "unsupported platform"))
    }

    @Test fun burstFramesWaitForTheNextRealMillisecond() {
        var ns = 0L
        val waits = mutableListOf<Long>()
        val clock = PictureClock({ ns }, { waits.add(it); ns += it }, 4_000_000_000_000L)
        ns = 591_100_000
        val first = clock.next()
        ns = 591_920_000
        val second = clock.next()
        assertEquals(first.first + 1, second.first)
        assertEquals(592_000L, second.second)
        assertEquals(listOf(80_000L), waits)
        ns = 625_000_000
        assertEquals(4_000_000_000_625L, clock.next().first)
        assertEquals(1, waits.size)
    }

    @Test fun earlyWakeStillMatchesTheEmbeddedTimestamp() {
        var ns = 0L
        var wakes = 0
        val clock = PictureClock({ ns }, { if (wakes++ > 0) ns += it }, 3_950_123_456_788L)
        clock.next()
        val (stamp, elapsed) = clock.next()
        assertEquals(2, wakes)
        val sample = SkydiveFrames.timedSample(ByteBuffer.wrap(byteArrayOf(0,0,1,101,1)), stamp, elapsed)
        sample.position(23)
        val seconds = sample.int.toLong() and 0xffffffffL
        val millis = ((sample.int.toLong() and 0xffffffffL) * 1000) shr 32
        assertEquals(stamp, seconds * 1000 + millis)
    }

    @Test fun timing() {
        val prefix = byteArrayOf(0,0,0,1,103,12,0,0,1,104,4)
        val slice = byteArrayOf(0,0,0,1,101,99,11)
        val input = ByteBuffer.wrap(prefix + slice)
        val sample = SkydiveFrames.timedSample(input, 3_950_123_456_789, 0L)
        val bytes = ByteArray(sample.remaining()).also { sample.get(it) }
        assertArrayEquals(prefix + byteArrayOf(0,0,0,1,6,5,40), bytes.copyOf(prefix.size+7))
        assertArrayEquals(slice, bytes.takeLast(slice.size).toByteArray())
        assertEquals(0, input.position())
        val time = ByteBuffer.wrap(bytes, prefix.size + 5 + 18, 8)
        assertEquals(3950123456L, time.int.toLong() and 0xffffffffL)
        assertEquals(789L, ((time.int.toLong() and 0xffffffffL) * 1000) shr 32)
    }
    @Test fun reusedBufferExposesOnlyThisFrame() {
        val storage = ByteBuffer.allocateDirect(4096)
        val prefix = byteArrayOf(0, 0, 1, 101)
        val large = ByteBuffer.wrap(prefix + ByteArray(1200) { 49 })
        SkydiveFrames.timedSample(large, 1050, 18, storage)
        val input = ByteBuffer.wrap(prefix + byteArrayOf(21, 7))
        val fresh = SkydiveFrames.timedSample(input, 2000, 0)
        val reused = SkydiveFrames.timedSample(input, 2000, 0, storage)
        assertEquals(fresh, reused)
        assertTrue(reused.isDirect)
        assertEquals(fresh.remaining(), reused.capacity())
    }
    @Test fun signaling() {
        val offer = SkydiveSignaling.offer("sdp")
        assertEquals("skydive", offer.getJSONObject("session").getString("type"))
        assertEquals(0, offer.getJSONObject("transport").getInt("dcid"))
        val ink = SkydiveSignaling.offer("sdp", SkydiveSignaling.Platform.MACOS_EVALUATION, true)
        fun drawing(o: JSONObject) = o.getJSONObject("session").getJSONObject("computer")
            .getJSONObject("drawing").getJSONArray("supported")
        assertEquals(0, drawing(offer).length())
        assertEquals(2, drawing(ink).length())
        assertEquals("ink", drawing(ink).getString(0))
        assertEquals("annotations.clear", drawing(ink).getString(1))
        val answer = JSONObject("""{"session":{"id":"a"},"transport":{"type":"webrtc","sdp":"v=0"}}""")
        assertEquals("a", SkydiveSignaling.parse(answer).id())
        answer.getJSONObject("transport").put("dcid", 1)
        assertThrows(java.io.IOException::class.java) { SkydiveSignaling.parse(answer) }
    }

    @Test fun frameKeepaliveBindsRepeatsToGenerationAndBoundaries() {
        var mono = 10_000_000_000L
        val keepalive = FrameKeepalive(intervalMs = 1_000L, nowNs = { mono })

        // Startup at blocked generation (-1) drops the frame and does not arm.
        assertNull(keepalive.admit(499_000_000_000L, 540, 1170, generation = -1, resizeEpoch = 0, resizing = false))
        assertFalse(keepalive.shouldArm(generation = 7, resizeEpoch = 0, resizing = false))

        // First eligible real frame passes through with monotonic delivery time and arms.
        val first = keepalive.admit(500_000_000_000L, 540, 1170, generation = 7, resizeEpoch = 0, resizing = false)
        assertNotNull(first)
        assertEquals(7L, first!!.generation)
        assertEquals(10_000_000_000L, first.timestampNs)
        assertFalse(first.repeated)
        assertTrue(keepalive.shouldArm(generation = 7, resizeEpoch = 0, resizing = false))

        // Unexpected duplicate raw timestamp without requestForce is rejected.
        mono += 200_000_000L
        assertNull(keepalive.admit(500_000_000_000L, 540, 1170, generation = 7, resizeEpoch = 0, resizing = false))

        // Busy texture skips force without clearing eligibility.
        assertFalse(keepalive.requestForce(generation = 7, resizeEpoch = 0, resizing = false, textureInUse = true))
        assertTrue(keepalive.shouldArm(generation = 7, resizeEpoch = 0, resizing = false))

        // Explicit idle force in the same generation/resize epoch delivers a fresh monotonic timestamp.
        mono += 800_000_000L
        assertTrue(keepalive.requestForce(generation = 7, resizeEpoch = 0, resizing = false, textureInUse = false))
        val repeat = keepalive.admit(500_000_000_000L, 540, 1170, generation = 7, resizeEpoch = 0, resizing = false)
        assertNotNull(repeat)
        assertEquals(7L, repeat!!.generation)
        assertEquals(11_000_000_000L, repeat.timestampNs)
        assertTrue(repeat.repeated)

        // Real frame arriving 200ms after a forced repeat keeps natural 200ms cadence (no +1ms clamp).
        mono += 200_000_000L
        val realAfterForce = keepalive.admit(500_900_000_000L, 540, 1170, generation = 7, resizeEpoch = 0, resizing = false)
        assertNotNull(realAfterForce)
        assertEquals(11_200_000_000L, realAfterForce!!.timestampNs)
        assertFalse(realAfterForce.repeated)

        // Real frame racing a queued forceFrame consumes pendingForce; trailing duplicate is dropped.
        mono += 1_000_000_000L
        assertTrue(keepalive.requestForce(generation = 7, resizeEpoch = 0, resizing = false, textureInUse = false))
        val racedReal = keepalive.admit(501_900_000_000L, 540, 1170, generation = 7, resizeEpoch = 0, resizing = false)
        assertNotNull(racedReal)
        assertFalse(racedReal!!.repeated)
        assertNull(keepalive.admit(501_900_000_000L, 540, 1170, generation = 7, resizeEpoch = 0, resizing = false))

        // Generation switch 7 -> 8 without callbacks rejects both a pending force and future ticks.
        mono += 1_000_000_000L
        assertTrue(keepalive.requestForce(generation = 7, resizeEpoch = 0, resizing = false, textureInUse = false))
        assertNull(keepalive.admit(501_900_000_000L, 540, 1170, generation = 8, resizeEpoch = 0, resizing = false))
        assertFalse(keepalive.requestForce(generation = 8, resizeEpoch = 0, resizing = false, textureInUse = false))

        // Transition 8 -> blocked(-1) -> 9 with a blocked frame rejects repeats and regressed timestamps.
        mono += 200_000_000L
        assertNotNull(keepalive.admit(502_500_000_000L, 540, 1170, generation = 8, resizeEpoch = 0, resizing = false))
        mono += 200_000_000L
        assertNull(keepalive.admit(502_800_000_000L, 540, 1170, generation = -1, resizeEpoch = 0, resizing = false))
        assertFalse(keepalive.shouldArm(generation = 9, resizeEpoch = 0, resizing = false))
        assertNull(keepalive.admit(502_800_000_000L, 540, 1170, generation = 9, resizeEpoch = 0, resizing = false))
        assertNull(keepalive.admit(502_500_000_000L, 540, 1170, generation = 9, resizeEpoch = 0, resizing = false))

        // Resize fence blocks repeats and old geometry until resizing ends and a matching real frame arrives.
        mono += 200_000_000L
        assertNotNull(keepalive.admit(503_000_000_000L, 540, 1170, generation = 9, resizeEpoch = 0, resizing = false, 540, 1170))
        assertFalse(keepalive.requestForce(generation = 9, resizeEpoch = 1, resizing = true, textureInUse = false))
        assertNull(keepalive.admit(503_500_000_000L, 540, 1170, generation = 9, resizeEpoch = 1, resizing = true, 1170, 540))
        assertNull(keepalive.admit(503_600_000_000L, 540, 1170, generation = 9, resizeEpoch = 1, resizing = false, 1170, 540))
        val rotated = keepalive.admit(503_700_000_000L, 1170, 540, generation = 9, resizeEpoch = 1, resizing = false, 1170, 540)
        assertNotNull(rotated)
        assertTrue(keepalive.shouldArm(generation = 9, resizeEpoch = 1, resizing = false))
    }

    @Test fun captureEpochsRejectsStaleQueuedFramesAndPreservesOriginalEpoch() {
        val epochs = CaptureEpochs(maxEntries = 4)
        // Non-increasing or negative registrations are rejected.
        assertFalse(epochs.register(1000L, -1L))
        assertTrue(epochs.register(1000L, 7L))
        assertFalse(epochs.register(1000L, 7L))
        assertFalse(epochs.register(999L, 7L))

        // Queued frame captured at 7 is rejected at encode when generation advances to 8.
        assertNull(epochs.beginEncode(1000L, currentGeneration = 8L))

        // Frame encoded at 7 completes with original epoch 7 even if generation later advances to 8.
        assertTrue(epochs.register(2000L, 7L))
        assertEquals(7L, epochs.beginEncode(2000L, currentGeneration = 7L))
        assertEquals(7L, epochs.completeEncode(2000L))
        assertNull(epochs.completeEncode(2000L))

        // Newer encode prunes skipped older pending frames, and cancelEncode cleans up in-flight.
        assertTrue(epochs.register(3000L, 8L))
        assertTrue(epochs.register(4000L, 8L))
        assertEquals(8L, epochs.beginEncode(4000L, currentGeneration = 8L))
        assertNull(epochs.beginEncode(3000L, currentGeneration = 8L))
        epochs.cancelEncode(4000L)
        assertNull(epochs.completeEncode(4000L))

        // Capacity bound evicts oldest entries.
        for (i in 1..6) assertTrue(epochs.register(5000L + i * 100L, 9L))
        assertNull(epochs.beginEncode(5100L, currentGeneration = 9L))
        assertNull(epochs.beginEncode(5200L, currentGeneration = 9L))
        assertEquals(9L, epochs.beginEncode(5300L, currentGeneration = 9L))
    }
}
