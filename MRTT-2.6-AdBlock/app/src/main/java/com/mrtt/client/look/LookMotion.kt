package com.mrtt.client.ui

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay

private fun motionAllowed(context: Context): Boolean = ValueAnimator.areAnimatorsEnabled() &&
    context.getSystemService(PowerManager::class.java)?.isPowerSaveMode != true

/**
 * Один общий кадр для всех украшений, 20 раз в секунду (или реже, если [step] кратно больше).
 * Все просыпаются в одни и те же моменты: иначе кадры кнопки, снега и точек складывались бы,
 * а каждый кадр — это перерисовка экрана.
 */
internal suspend fun slowFrame(step: Long = 50L, draw: (Long) -> Unit) {
    delay(step - SystemClock.uptimeMillis() % step)
    withFrameMillis(draw)
}

/** Можно ли двигать украшения: нет экономии батареи, и анимации в Android включены. */
@Composable
internal fun rememberMotionAllowed(): Boolean {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var allowed by remember { mutableStateOf(motionAllowed(context)) }
    DisposableEffect(context, owner) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { allowed = motionAllowed(context) }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) allowed = motionAllowed(context) }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            runCatching { context.unregisterReceiver(receiver) }
        }
    }
    return allowed
}
