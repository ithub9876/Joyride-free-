package inc.`fun`.joyride.agent

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import inc.`fun`.joyride.agent.provider.CoordinateSpace
import inc.`fun`.joyride.skydive.SkydiveEditor
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlin.math.roundToInt

/**
 * Captures a compact accessibility tree summary and resolves node info under screen coordinates.
 */
object AccessibilityTreeSnapshot {
    data class Snapshot(
        val packageName: String,
        val summaryText: String,
        val focusedNode: ScreenNodeContext?
    )

    fun capture(
        ax: SkydiveWindows,
        screen: Rect,
        space: CoordinateSpace,
        frameWidth: Int,
        frameHeight: Int
    ): Snapshot {
        val target = runCatching { ax.target() }.getOrNull()
        val root = runCatching { ax.rootInActiveWindow }.getOrNull()
            ?: return Snapshot(
                packageName = target?.app.orEmpty(),
                summaryText = "",
                focusedNode = null
            )

        val pkg = target?.app ?: root.packageName?.toString().orEmpty()
        val focused = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            ?.let { toContext(it) }

        val lines = mutableListOf<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        val bounds = Rect()

        while (queue.isNotEmpty() && visited < MAX_VISITED && lines.size < MAX_NODES) {
            val node = queue.removeFirst()
            visited++
            val isSensitive = node.isPassword || SkydiveEditor.sensitive(node.inputType)
            if (node.isVisibleToUser && screen.width() > 0 && screen.height() > 0) {
                node.getBoundsInScreen(bounds)
                val validRect = !bounds.isEmpty && bounds.width() > 4 && bounds.height() > 4
                if (validRect) {
                    val cx = mapAxis(bounds.exactCenterX(), screen.width(), frameWidth, space)
                    val cy = mapAxis(bounds.exactCenterY(), screen.height(), frameHeight, space)
                    if (isSensitive) {
                        lines += "protected_input @($cx,$cy)"
                    } else {
                        val rawText = node.text?.toString()?.trim().orEmpty()
                        val desc = node.contentDescription?.toString()?.trim().orEmpty()
                        val label = when {
                            rawText.isNotEmpty() && !node.isShowingHintText -> rawText
                            desc.isNotEmpty() -> desc
                            else -> ""
                        }
                        if (node.isEditable || node.isClickable || node.isScrollable || label.isNotEmpty()) {
                            val role = when {
                                node.isEditable -> "editable"
                                node.isClickable -> "clickable"
                                node.isScrollable -> "scrollable"
                                else -> "text"
                            }
                            if (label.isNotEmpty() || node.isEditable || node.isClickable) {
                                val clean = label.replace('\n', ' ').take(48)
                                lines += if (clean.isNotEmpty()) "$role \"$clean\" @($cx,$cy)" else "$role @($cx,$cy)"
                            }
                        }
                    }
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
        }

        val summary = buildString {
            if (pkg.isNotBlank()) append("App: ").append(pkg).append('\n')
            for (entry in lines) {
                if (length + entry.length > MAX_CHARS) break
                append(entry).append('\n')
            }
        }.trim()

        return Snapshot(packageName = pkg, summaryText = summary, focusedNode = focused)
    }

    fun findNodeAt(ax: SkydiveWindows, screenX: Float, screenY: Float): ScreenNodeContext? {
        val root = runCatching { ax.rootInActiveWindow }.getOrNull() ?: return null
        val xi = screenX.roundToInt()
        val yi = screenY.roundToInt()
        val rect = Rect()
        var candidate: AccessibilityNodeInfo? = null
        var smallestArea = Long.MAX_VALUE

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_VISITED) {
            val node = queue.removeFirst()
            visited++
            if (!node.isVisibleToUser) continue
            node.getBoundsInScreen(rect)
            if (rect.contains(xi, yi)) {
                val area = rect.width().toLong() * rect.height().toLong()
                val meaningful = node.isClickable || node.isEditable || node.isPassword ||
                    !node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank()
                if (meaningful && area in 1L..smallestArea) {
                    smallestArea = area
                    candidate = node
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let(queue::addLast)
                }
            }
        }
        return candidate?.let { toContext(it) }
    }

    fun toContext(node: AccessibilityNodeInfo): ScreenNodeContext {
        val sensitive = node.isPassword || SkydiveEditor.sensitive(node.inputType)
        val label = if (sensitive) "" else {
            node.text?.toString()?.takeIf { it.isNotBlank() && !node.isShowingHintText }
                ?: node.contentDescription?.toString().orEmpty()
        }
        return ScreenNodeContext(
            label = label.trim(),
            viewId = node.viewIdResourceName.orEmpty(),
            isPassword = sensitive,
            isEditable = node.isEditable
        )
    }

    private fun mapAxis(pos: Float, screenExtent: Int, frameExtent: Int, space: CoordinateSpace): Int {
        val ratio = (pos / screenExtent.coerceAtLeast(1)).coerceIn(0f, 1f)
        return when (space) {
            CoordinateSpace.NORM_1000 -> (ratio * 1000f).roundToInt()
            CoordinateSpace.PIXEL -> {
                val target = if (frameExtent > 0) frameExtent else screenExtent
                (ratio * target).roundToInt()
            }
        }
    }

    private const val MAX_VISITED = 120
    private const val MAX_NODES = 34
    private const val MAX_CHARS = 1800
}
