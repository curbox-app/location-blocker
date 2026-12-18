package neth.iecal.curbox.clocationblocker

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import neth.iecal.curbox.clocationblocker.ui.theme.LocationBlockerTheme

/** Exported only for Curbox's authenticated, one-attempt result handoff. */
class CheckLocationActivity : ComponentActivity() {
    private lateinit var place: Place
    private lateinit var requestId: String
    private lateinit var expectedCaller: String
    private lateinit var reader: LocationReader
    private var state by mutableStateOf<CheckState?>(null)
    private var checking: Job? = null
    /** True while Android's permission dialog is up, so a recreated screen doesn't ask twice. */
    private var asking = false
    private val permission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        asking = false
        if (reader.permitted()) checkLocation()
        else state = CheckState.Done(Verdict(null, NEEDS_PERMISSION, Fixable.Permission))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        val store = PlaceStore(this)
        val id = intent.getStringExtra("condition_id")
        val challenge = intent.getStringExtra("request_id")
        val caller = store.curboxPackage
        val saved = store.places().firstOrNull { it.id == id }
        if (intent.action != "neth.iecal.curbox.api.CHECK_UNLOCK_CONDITION" || caller == null ||
            callingPackage != caller || saved == null || challenge.isNullOrBlank() || challenge.length > 100) {
            finish(); return
        }
        place = saved; requestId = challenge; expectedCaller = caller; reader = LocationReader(this)
        enableEdgeToEdge()
        setContent { LocationBlockerTheme {
            Scaffold { padding ->
                Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 24.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Spacer(Modifier.weight(1f))
                    Text(if (place.inverse) "Checking you're away from" else "Checking you're at", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(place.name, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(32.dp))
                    CheckView(place, state ?: CheckState.Checking(null))
                    Spacer(Modifier.weight(1f))
                    val verdict = (state as? CheckState.Done)?.verdict
                    if (verdict != null && verdict.problem != null) when (verdict.fixable) {
                        Fixable.Permission -> Button(onClick = ::allowLocation, Modifier.fillMaxWidth().height(52.dp)) { Text("Allow location") }
                        Fixable.LocationOff -> Button(onClick = { open(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) },
                            Modifier.fillMaxWidth().height(52.dp)) { Text("Turn on location") }
                        null -> Button(onClick = ::begin, Modifier.fillMaxWidth().height(52.dp)) { Text("Try again") }
                    }
                    if (verdict?.problem != null || verdict == null)
                        TextButton(onClick = { finish() }, Modifier.fillMaxWidth()) { Text("Keep apps blocked") }
                }
            }
        } }
        // Also runs after the screen is recreated: the check that was running died with the old one.
        asking = savedInstanceState?.getBoolean(ASKING) == true
        if (!asking) begin()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(ASKING, asking)
    }

    /** Coming back from settings with the problem fixed starts the check again on its own. */
    override fun onResume() {
        super.onResume()
        if (!::reader.isInitialized) return
        val fixable = (state as? CheckState.Done)?.verdict?.fixable ?: return
        if ((fixable == Fixable.Permission && reader.permitted()) || (fixable == Fixable.LocationOff && reader.enabled())) begin()
    }

    private fun begin() {
        if (checking?.isActive == true || asking) return
        if (reader.permitted()) checkLocation() else askPermission()
    }

    private fun askPermission() {
        asking = true
        permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    /** Asks again while Android still shows its dialog; once it won't, the app's settings page is the only way. */
    private fun allowLocation() {
        if (shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)) askPermission()
        else open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    private fun open(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure {
            state = CheckState.Done(Verdict(null, "Couldn't open settings. Open them yourself, then tap Try again."))
        }
    }

    private fun checkLocation() {
        if (checking?.isActive == true) return
        state = CheckState.Checking(null)
        checking = lifecycleScope.launch {
            try {
                val verdict = verifyLocation(reader, place) { state = CheckState.Checking(it) }
                // Re-read local authoritative state immediately before approving this attempt.
                val store = PlaceStore(this@CheckLocationActivity)
                val stillValid = store.curboxPackage == expectedCaller && store.places().any { it == place } && place.inHoursNow()
                if (verdict.problem == null && stillValid) {
                    setResult(RESULT_OK, Intent().putExtra("request_id", requestId))
                    state = CheckState.Done(verdict)
                    delay(700); finish()
                } else state = CheckState.Done(if (verdict.problem != null) verdict
                    else Verdict(verdict.reading, "This place was changed. Start again from Curbox."))
            } catch (e: CancellationException) { throw e
            } catch (_: Exception) { state = CheckState.Done(Verdict(null, "Couldn't check your location. Apps stay blocked.")) }
        }
    }

    private companion object { const val ASKING = "asking" }
}
