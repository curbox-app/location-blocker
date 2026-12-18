package neth.iecal.curbox.clocationblocker

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.Calendar
import kotlin.math.roundToInt

/** A published place is immutable: changing its meaning requires a new requirement ID. */
data class Place(
    val id: String = "place_" + UUID.randomUUID().toString().replace("-", ""),
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val radius: Int,
    val accuracy: Int = defaultAccuracy(radius),
    val rejectMock: Boolean = true,
    val timed: Boolean = false,
    val startMinute: Int = 540,
    val endMinute: Int = 1080,
    val days: Set<Int> = (1..7).toSet(),
    /** When true, apps unlock anywhere except inside this area. */
    val inverse: Boolean = false
) {
    fun inHours(day: Int, minute: Int): Boolean {
        if (!timed) return true
        if (startMinute == endMinute) return day in days
        return if (startMinute < endMinute) day in days && minute >= startMinute && minute < endMinute
        else (day in days && minute >= startMinute) ||
            ((if (day == 1) 7 else day - 1) in days && minute < endMinute)
    }
    fun inHoursNow(): Boolean = Calendar.getInstance().let {
        inHours(it.get(Calendar.DAY_OF_WEEK), it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE))
    }
}

/** The loosest location precision accepted for an area: rough enough to work indoors, tight enough to mean something. */
fun defaultAccuracy(radius: Int) = (radius / 2).coerceIn(20, 100).coerceAtMost(radius - 10)

class PlaceStore(context: Context) {
    private val prefs = context.getSharedPreferences("places", Context.MODE_PRIVATE)
    var curboxPackage: String?
        get() = prefs.getString("curbox", null)
        set(value) { prefs.edit().putString("curbox", value).commit() }
    /** An entry that can't be read is skipped on its own, so one bad entry can't make the next save wipe the rest. */
    fun places(): List<Place> {
        val array = runCatching { JSONArray(prefs.getString("places", "[]")) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { i -> runCatching { array.getJSONObject(i).let { j ->
            Place(j.getString("id"), j.getString("name"), j.getDouble("lat"), j.getDouble("lon"),
                j.getInt("radius"), j.getInt("accuracy"), j.getBoolean("rejectMock"),
                j.getBoolean("timed"), j.getInt("start"), j.getInt("end"),
                j.getString("days").split(",").filter { it.isNotEmpty() }.map { it.toInt() }.toSet(),
                j.optBoolean("inverse", false))
        } }.getOrNull() }
    }
    fun save(places: List<Place>): Boolean = prefs.edit().putString("places", JSONArray().apply {
        places.forEach { p -> put(JSONObject().apply {
            put("id", p.id); put("name", p.name); put("lat", p.latitude); put("lon", p.longitude)
            put("radius", p.radius); put("accuracy", p.accuracy); put("rejectMock", p.rejectMock)
            put("timed", p.timed); put("start", p.startMinute); put("end", p.endMinute)
            put("days", p.days.sorted().joinToString(",")); put("inverse", p.inverse)
        }) }
    }.toString()).commit()
}

object LocationPolicy {
    const val MAX_AGE_MS = 30_000L
    /** The longest a check listens before judging the best fix it got. */
    const val CHECK_TIMEOUT_MS = 20_000L
    /** How long a check listens before a clear "you're not there" may end it early. */
    const val SETTLE_MS = 5_000L

    /**
     * True when a fix that's precise enough to count has its whole uncertainty on the wrong side of
     * the edge. More waiting won't change the answer, so the check can say so straight away.
     */
    fun clearlyWrongSide(place: Place, distance: Float, accuracy: Float): Boolean =
        distance.isFinite() && accuracy.isFinite() && accuracy > 0 && accuracy <= place.accuracy &&
            if (place.inverse) distance + accuracy < place.radius else distance - accuracy > place.radius

    /**
     * When to stop sampling a new place's center: five precise fixes (a few seconds outdoors), or
     * anything usable after 10 s (indoors rarely gets better than ±15 m), or 20 s regardless.
     */
    fun centerSettled(elapsedMs: Long, accuracies: List<Float>): Boolean =
        accuracies.count { it <= 15f } >= 5 || (elapsedMs >= 10_000 && accuracies.any { it <= 100f }) || elapsedMs >= 20_000

    /**
     * Half of the reported uncertainty must still fit inside the area (or, for an inverse place,
     * outside it). Requiring all of it made honest indoor readings fail; ignoring it lets a rough
     * fix near the edge pass.
     */
    fun rejection(place: Place, distance: Float, accuracy: Float, ageMs: Long, mock: Boolean): String? = when {
        !place.inHoursNow() -> "${place.name} only counts during the times you set. Apps stay blocked for now."
        place.rejectMock && mock -> "A fake location app is running. Turn it off and try again."
        ageMs < 0 || ageMs > MAX_AGE_MS -> "Your phone gave an old location. Try again."
        !accuracy.isFinite() || accuracy <= 0 -> "Couldn't get a clear location. Move near a window or step outside."
        accuracy > place.accuracy -> "Your location is too rough right now (±${accuracy.roundToInt()} m). Move near a window or step outside."
        !distance.isFinite() -> "Couldn't work out where you are. Try again."
        place.inverse -> when {
            distance - accuracy / 2 > place.radius -> null
            distance > place.radius -> "You're just outside ${place.name}. Move a little further away."
            else -> "You're at ${place.name}. Apps only unlock away from here."
        }
        distance + accuracy / 2 <= place.radius -> null
        distance <= place.radius -> "You're right at the edge of ${place.name}. Move a little closer to the middle."
        else -> "You're about ${meters(distance)} from ${place.name}. You need to be within ${meters(place.radius.toFloat())}."
    }
}

fun meters(value: Float): String = when {
    !value.isFinite() -> "unknown distance"
    value >= 10_000 -> "${(value / 1000).roundToInt()} km"
    value >= 1000 -> "%.1f km".format(java.util.Locale.US, value / 1000)
    value >= 100 -> "${(value / 10).roundToInt() * 10} m"
    else -> "${value.roundToInt()} m"
}
