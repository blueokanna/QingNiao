package com.blue.qingniao

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [32], application = Application::class)
class SmsBroadcastCompletionTest {
    private val main = shadowOf(Looper.getMainLooper())

    @Test fun coldStartTimeCountsTowardTheBroadcastDeadline() {
        var finishes = 0
        val now = SystemClock.uptimeMillis()
        val broadcast = SmsBroadcastCompletion(now, now - 6_000) { finishes++ }
        broadcast.finishByDeadline()
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(0, finishes)
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(1, finishes)
    }

    @Test fun slowIntakeCannotAcknowledgeBeforeJournalCommit() {
        var finishes = 0
        val broadcast = SmsBroadcastCompletion { finishes++ }
        main.idleFor(Duration.ofSeconds(9))
        assertEquals(0, finishes)
        broadcast.finishByDeadline()
        main.idle()
        broadcast.finish()
        assertEquals(1, finishes)
    }

    @Test fun slowProviderUsesRemainingBroadcastBudgetAfterCommit() {
        var finishes = 0
        val broadcast = SmsBroadcastCompletion { finishes++ }
        main.idleFor(Duration.ofSeconds(5))
        broadcast.finishByDeadline()
        main.idleFor(Duration.ofSeconds(2))
        assertEquals(0, finishes)
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(1, finishes)
        broadcast.finish()
        assertEquals(1, finishes)
    }

    @Test fun successfulDeliveryReleasesBroadcastImmediatelyAndCancelsTimeout() {
        var finishes = 0
        val broadcast = SmsBroadcastCompletion { finishes++ }
        broadcast.finishByDeadline()
        broadcast.finish()
        assertEquals(1, finishes)
        main.idleFor(Duration.ofSeconds(10))
        assertEquals(1, finishes)
    }
}
