package neth.iecal.curbox.clocationblocker

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.max

class LocationReader(private val context: Context) {
    private val manager = context.getSystemService(LocationManager::class.java)

    fun permitted() = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    fun enabled() = runCatching { LocationManagerCompat.isLocationEnabled(manager) }.getOrDefault(false)

    private fun providers(): List<String> = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, FUSED)
        .filter { runCatching { it in manager.allProviders && manager.isProviderEnabled(it) }.getOrDefault(false) }

    /**
     * Live fixes from every enabled provider at once, so a quick Wi-Fi fix shows up while GPS is
     * still warming up. Each provider is asked for high accuracy explicitly: the legacy
     * requestLocationUpdates(provider, time, distance) call asks the fused provider for low power,
     * which keeps it on rough network fixes. Cached fixes are never used, not even recent ones: a
     * last-known fix can predate walking out of the area, and Android only refreshes it while
     * something is listening.
     */
    @SuppressLint("MissingPermission")
    fun fixes(): Flow<Location> = callbackFlow {
        val listener = LocationListenerCompat { trySend(it) }
        val providers = providers()
        // One provider failing (say, a missing GPS chip) mustn't stop the others.
        val listening = providers.count { provider ->
            runCatching { LocationManagerCompat.requestLocationUpdates(manager, provider, REQUEST, listener, Looper.getMainLooper()) }.isSuccess
        }
        if (listening == 0) close()
        awaitClose { runCatching { LocationManagerCompat.removeUpdates(manager, listener) } }
    }.filter { it.fresh() }

    /**
     * Averages fixes into one center, weighted by precision, so a saved place isn't thrown off by
     * one noisy reading. Stops when [LocationPolicy.centerSettled] says there's enough, or as soon
     * as [stop] returns true once there's at least one fix.
     */
    suspend fun center(onProgress: (best: Location, count: Int) -> Unit = { _, _ -> }, stop: () -> Boolean = { false }): Location? {
        if (!permitted()) return null
        val samples = mutableListOf<Location>()
        val started = SystemClock.elapsedRealtime()
        coroutineScope {
            val listening = launch {
                fixes().collect { fix ->
                    if (!fix.isMockFix()) { samples += fix; onProgress(samples.minBy { it.accuracy }, samples.size) }
                }
            }
            while (listening.isActive) {
                val elapsed = SystemClock.elapsedRealtime() - started
                if ((stop() && samples.isNotEmpty()) || LocationPolicy.centerSettled(elapsed, samples.map { it.accuracy })) break
                delay(200)
            }
            listening.cancel()
        }
        val best = samples.minByOrNull { it.accuracy } ?: return null
        val good = samples.filter { it.accuracy <= max(best.accuracy * 1.5f, 10f) }
        val weights = good.map { 1.0 / (it.accuracy.toDouble() * it.accuracy) }
        val total = weights.sum()
        return Location(best).apply {
            latitude = good.indices.sumOf { good[it].latitude * weights[it] } / total
            longitude = good.indices.sumOf { good[it].longitude * weights[it] } / total
        }
    }

    private companion object {
        /** LocationManager.FUSED_PROVIDER is only public from Android 12, but the provider exists on older phones too. */
        const val FUSED = "fused"
        val REQUEST = LocationRequestCompat.Builder(1_000L)
            .setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY)
            .setMinUpdateIntervalMillis(0L)
            // A safety net: Android stops the request even if it somehow outlives the check.
            .setDurationMillis(60_000L)
            .build()
    }
}

fun Location.isMockFix(): Boolean = if (Build.VERSION.SDK_INT >= 31) isMock else @Suppress("DEPRECATION") isFromMockProvider
fun Location.ageMs(): Long = (SystemClock.elapsedRealtimeNanos() - elapsedRealtimeNanos) / 1_000_000
private fun Location.fresh() = hasAccuracy() && accuracy.isFinite() && accuracy > 0 && ageMs() in 0..LocationPolicy.MAX_AGE_MS

/** Where a fix sits relative to a place: [bearing] is degrees clockwise from north, seen from the center. */
data class Reading(val distance: Float, val bearing: Float, val accuracy: Float)

/** Something the person can fix from settings, so the check screen can offer the right button. */
enum class Fixable { Permission, LocationOff }
data class Verdict(val reading: Reading?, val problem: String?, val fixable: Fixable? = null)

const val NEEDS_PERMISSION = "Location Blocker needs precise location. Turn it on in the app's settings."
const val LOCATION_OFF = "Your phone's location is off. Turn it on and try again."

fun Location.readingFor(place: Place): Reading {
    val result = FloatArray(2)
    Location.distanceBetween(place.latitude, place.longitude, latitude, longitude, result)
    return Reading(result[0], result[1], if (hasAccuracy()) accuracy else Float.NaN)
}

/** Prefers real fixes over simulated ones when the place refuses those, then the most precise. */
private fun Location.betterThan(other: Location, rejectMock: Boolean): Boolean =
    if (rejectMock && isMockFix() != other.isMockFix()) !isMockFix() else accuracy <= other.accuracy

/**
 * Approves as soon as one fix passes. Otherwise keeps listening, because precision usually improves
 * over the first seconds, up to [LocationPolicy.CHECK_TIMEOUT_MS]. Once [LocationPolicy.SETTLE_MS]
 * have passed, it stops early if a fix that's precise enough clearly puts you on the wrong side, so
 * a failing check doesn't make you wait out the whole limit.
 */
suspend fun verifyLocation(reader: LocationReader, place: Place, onReading: (Reading) -> Unit = {}): Verdict {
    if (!place.inHoursNow()) return Verdict(null, "${place.name} only counts during the times you set. Apps stay blocked for now.")
    if (!reader.permitted()) return Verdict(null, NEEDS_PERMISSION, Fixable.Permission)
    if (!reader.enabled()) return Verdict(null, LOCATION_OFF, Fixable.LocationOff)
    fun judge(fix: Location) = fix.readingFor(place).let { LocationPolicy.rejection(place, it.distance, it.accuracy, fix.ageMs(), fix.isMockFix()) }
    val started = SystemClock.elapsedRealtime()
    var best: Location? = null
    withTimeoutOrNull(LocationPolicy.CHECK_TIMEOUT_MS) {
        reader.fixes().firstOrNull { fix ->
            val passes = judge(fix) == null
            if (passes || best.let { it == null || fix.betterThan(it, place.rejectMock) }) { best = fix; onReading(fix.readingFor(place)) }
            passes || best!!.let { b ->
                SystemClock.elapsedRealtime() - started >= LocationPolicy.SETTLE_MS && !(place.rejectMock && b.isMockFix()) &&
                    b.readingFor(place).let { LocationPolicy.clearlyWrongSide(place, it.distance, it.accuracy) }
            }
        }
    }
    // A fix that went stale while nothing better arrived is the same as no fix at all.
    val fix = best?.takeIf { it.fresh() } ?: return if (!reader.enabled()) Verdict(null, LOCATION_OFF, Fixable.LocationOff)
        else Verdict(null, "Couldn't find your location. Move near a window or step outside and try again.")
    return Verdict(fix.readingFor(place), judge(fix))
}
