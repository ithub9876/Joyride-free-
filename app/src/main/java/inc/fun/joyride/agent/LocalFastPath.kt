package inc.`fun`.joyride.agent

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import java.util.Locale

/**
 * Resolves and executes simple local actions (like "open YouTube", "go home", "go back")
 * in milliseconds without waiting for a cloud LLM vision round-trip.
 */
object LocalFastPath {

    data class AppCandidate(
        val label: String,
        val packageName: String
    )

    sealed interface ParsedIntent {
        data class LaunchApp(val appQuery: String, val remainingTask: String? = null) : ParsedIntent
        data class GlobalAction(val actionId: Int, val summary: String) : ParsedIntent
    }

    sealed interface ExecutionResult {
        data class Completed(val summary: String) : ExecutionResult
        data class PreLaunched(val appLabel: String, val remainingTask: String) : ExecutionResult
    }

    private val OPEN_ONLY_REGEX = Regex(
        """(?i)^(?:please\s+)?(?:open|launch|start|go\s+to|switch\s+to)\s+(?:the\s+)?(.+?)(?:\s+app)?[.!?]*$"""
    )
    private val COMPOUND_OPEN_REGEX = Regex(
        """(?i)^(?:please\s+)?(?:open|launch|start)\s+(?:the\s+)?([a-z0-9 .+\-_']+?)(?:\s+app)?\s*(?:,|;|\band\b|\bthen\b|\bto\b)\s+(.+)$"""
    )
    private val MULTI_STEP_HINTS = listOf(
        " and ", " then ", " search ", " play ", " send ", " message ", " call ", " scroll ", " click ", " tap ", " type ", " write ", " check "
    )

    fun parse(task: String): ParsedIntent? {
        val clean = task.trim()
        if (clean.isEmpty()) return null
        val lower = clean.lowercase(Locale.US).trimEnd('.', '!', '?')

        when (lower) {
            "go home", "home", "home screen", "go to home", "go to home screen" ->
                return ParsedIntent.GlobalAction(AccessibilityService.GLOBAL_ACTION_HOME, "Went Home")
            "go back", "back" ->
                return ParsedIntent.GlobalAction(AccessibilityService.GLOBAL_ACTION_BACK, "Went Back")
            "recent apps", "open recent apps", "recents" ->
                return ParsedIntent.GlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS, "Opened Recent Apps")
            "notifications", "open notifications", "show notifications" ->
                return ParsedIntent.GlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, "Opened Notifications")
        }

        val compound = COMPOUND_OPEN_REGEX.matchEntire(clean)
        if (compound != null) {
            val app = compound.groupValues[1].trim()
            val rest = compound.groupValues[2].trim()
            if (app.isNotEmpty() && rest.isNotEmpty() && !looksPossessiveOrFile(app)) {
                return ParsedIntent.LaunchApp(appQuery = app, remainingTask = rest)
            }
        }

        val single = OPEN_ONLY_REGEX.matchEntire(clean) ?: return null
        val candidate = single.groupValues[1].trim()
        if (candidate.isEmpty() || looksPossessiveOrFile(candidate)) return null
        val padded = " $candidate ".lowercase(Locale.US)
        if (MULTI_STEP_HINTS.any { it in padded }) return null
        return ParsedIntent.LaunchApp(appQuery = candidate, remainingTask = null)
    }

    private fun looksPossessiveOrFile(query: String): Boolean {
        val lower = query.lowercase(Locale.US)
        return lower.startsWith("my ") ||
            lower.startsWith("this ") ||
            lower.startsWith("that ") ||
            lower.startsWith("last ") ||
            lower.startsWith("latest ") ||
            lower.startsWith("recent ") ||
            lower.contains("email") ||
            lower.contains("notification")
    }

    fun findBestMatch(query: String, installed: List<AppCandidate>): AppCandidate? {
        val needle = normalize(query)
        if (needle.isEmpty()) return null

        // 1. Exact normalized label match ("youtube" == "YouTube").
        installed.firstOrNull { normalize(it.label) == needle }?.let { return it }
        // 2. Exact match on last package segment ("com.google.android.youtube" -> "youtube").
        installed.firstOrNull {
            it.packageName.substringAfterLast('.').lowercase(Locale.US) == needle
        }?.let { return it }
        // 3. Label starts with query ("google chrome" or "yt music").
        installed.firstOrNull { normalize(it.label).startsWith(needle) }?.let { return it }
        // 4. Word-boundary match inside label.
        installed.firstOrNull { cand ->
            val words = normalizeParts(cand.label)
            needle in words || words.any { it.startsWith(needle) && needle.length >= 3 }
        }?.let { return it }
        // 5. Substring match on package name if >= 4 chars.
        if (needle.length >= 4) {
            installed.firstOrNull { normalize(it.packageName).contains(needle) }?.let { return it }
        }
        return null
    }

    fun tryExecute(context: Context, ax: AccessibilityService?, task: String): ExecutionResult? {
        val parsed = parse(task) ?: return null
        return when (parsed) {
            is ParsedIntent.GlobalAction -> {
                if (ax != null && ax.performGlobalAction(parsed.actionId)) {
                    ExecutionResult.Completed(parsed.summary)
                } else {
                    null
                }
            }
            is ParsedIntent.LaunchApp -> {
                val apps = queryInstalledApps(context)
                val match = findBestMatch(parsed.appQuery, apps) ?: return null
                val launch = context.packageManager.getLaunchIntentForPackage(match.packageName)
                    ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    ?: return null
                val launched = runCatching {
                    context.startActivity(launch)
                    true
                }.getOrDefault(false)
                if (!launched) return null
                if (parsed.remainingTask.isNullOrBlank()) {
                    ExecutionResult.Completed("Opened ${match.label}")
                } else {
                    ExecutionResult.PreLaunched(
                        appLabel = match.label,
                        remainingTask = "In ${match.label}, ${parsed.remainingTask}"
                    )
                }
            }
        }
    }

    private fun queryInstalledApps(context: Context): List<AppCandidate> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        val selfPkg = context.packageName
        return resolved.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            if (pkg == selfPkg) return@mapNotNull null
            val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
            if (label.isEmpty()) return@mapNotNull null
            AppCandidate(label = label, packageName = pkg)
        }.distinctBy { it.packageName }
    }

    private fun normalize(value: String): String =
        value.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")

    private fun normalizeParts(value: String): List<String> =
        value.lowercase(Locale.US).split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
}
