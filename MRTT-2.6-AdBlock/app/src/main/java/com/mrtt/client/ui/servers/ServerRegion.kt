package com.mrtt.client.ui

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mrtt.client.ConnectionProfile
import com.mrtt.client.ProfileCountries
import com.mrtt.client.lookupCountry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal suspend fun lookupServerCountry(address: String): String = lookupCountry(address)

private val flagCache = ConcurrentHashMap<String, ImageBitmap>()

/** Флаг из приложения: виден и без интернета. */
internal fun loadFlag(context: Context, country: String): ImageBitmap? = flagCache[country] ?: runCatching {
    context.assets.open("flags/${country.lowercase(Locale.ROOT)}.webp").use { BitmapFactory.decodeStream(it)?.asImageBitmap() }
}.getOrNull()?.also { flagCache[country] = it }

@Composable
internal fun ServerCountryFlag(country: String, width: Dp = 20.dp) {
    if (country.length != 2) return
    val context = LocalContext.current
    val flag by produceState<ImageBitmap?>(flagCache[country], country) {
        value = flagCache[country] ?: withContext(Dispatchers.IO) { loadFlag(context, country) }
    }
    flag?.let {
        Image(it, Locale("", country).displayCountry, Modifier.size(width, width * .75f).clip(RoundedCornerShape(2.dp)),
            contentScale = ContentScale.FillBounds)
    }
}

/** Флаг профиля. При каскаде — страна выхода: её видят сайты. */
@Composable
internal fun ProfileFlag(profile: ConnectionProfile, width: Dp = 20.dp) {
    val context = LocalContext.current
    val saved by remember(context) { ProfileCountries.flow(context) }.collectAsStateWithLifecycle()
    ProfileCountries.route(saved.orEmpty(), profile).lastOrNull()?.let { ServerCountryFlag(it, width) }
}
