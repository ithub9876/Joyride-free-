package inc.`fun`.joyride.agent

import android.accessibilityservice.AccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalFastPathTest {
    private val sampleApps = listOf(
        LocalFastPath.AppCandidate("YouTube", "com.google.android.youtube"),
        LocalFastPath.AppCandidate("YT Music", "com.google.android.apps.youtube.music"),
        LocalFastPath.AppCandidate("WhatsApp", "com.whatsapp"),
        LocalFastPath.AppCandidate("Settings", "com.android.settings"),
        LocalFastPath.AppCandidate("Google Chrome", "com.android.chrome")
    )

    @Test
    fun parsesSimpleOpenAndGlobalCommands() {
        assertEquals(
            LocalFastPath.ParsedIntent.LaunchApp("YouTube", null),
            LocalFastPath.parse("open YouTube")
        )
        assertEquals(
            LocalFastPath.ParsedIntent.LaunchApp("Spotify", null),
            LocalFastPath.parse("Please launch the Spotify app!")
        )
        assertEquals(
            LocalFastPath.ParsedIntent.GlobalAction(AccessibilityService.GLOBAL_ACTION_HOME, "Went Home"),
            LocalFastPath.parse("go home")
        )
        assertEquals(
            LocalFastPath.ParsedIntent.GlobalAction(AccessibilityService.GLOBAL_ACTION_BACK, "Went Back"),
            LocalFastPath.parse("go back")
        )
    }

    @Test
    fun parsesCompoundOpenIntoPreLaunchAndRemainingTask() {
        assertEquals(
            LocalFastPath.ParsedIntent.LaunchApp("YouTube", "search lo-fi beats"),
            LocalFastPath.parse("open YouTube and search lo-fi beats")
        )
        assertNull(LocalFastPath.parse("open my latest email"))
    }

    @Test
    fun matchesInstalledAppsAccurately() {
        assertEquals("com.google.android.youtube", LocalFastPath.findBestMatch("YouTube", sampleApps)?.packageName)
        assertEquals("com.android.chrome", LocalFastPath.findBestMatch("chrome", sampleApps)?.packageName)
        assertEquals("com.whatsapp", LocalFastPath.findBestMatch("WhatsApp", sampleApps)?.packageName)
        assertEquals("com.android.settings", LocalFastPath.findBestMatch("settings", sampleApps)?.packageName)
    }
}
