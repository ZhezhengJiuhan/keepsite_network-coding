package io.github.youxiangyu.keepsite.peer

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Confirm the package manager can extract and load the actual WebRTC binary without a server. */
@RunWith(AndroidJUnit4::class)
class WebRtcPackagingTest {
    @Test fun initializesNativeDataChannelAndGeneratesOffer() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val offers = ArrayBlockingQueue<Result<RtcDescription>>(1)
        AndroidRtcFactory(context).use { factory ->
            factory.create(object : RtcPeer.Listener {
                override fun ice(ice: RtcIce?) = Unit
                override fun channel(channel: RtcChannel) = Unit
                override fun failed() { offers.offer(Result.failure(IllegalStateException("Peer initialization failed"))) }
            }).use { peer ->
                peer.createChannel("packaging").use { channel ->
                    assertEquals("packaging", channel.label)
                    peer.createLocal("offer") { offers.offer(it) }
                    val local = checkNotNull(offers.poll(15, TimeUnit.SECONDS)).getOrThrow()
                    assertEquals("offer", local.type)
                    assertTrue(local.sdp.contains("m=application"))
                    assertTrue(local.sdp.contains("webrtc-datachannel"))
                }
            }
        }
    }
}
