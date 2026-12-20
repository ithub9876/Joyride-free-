package inc.`fun`.joyride.agent

import inc.`fun`.joyride.agent.provider.CoordinateSpace

sealed interface AgentCommand {
    val signature: String

    data class Move(val x: Float, val y: Float) : AgentCommand {
        override val signature: String get() = "move:${x.toInt()}:${y.toInt()}"
    }

    data class Click(val x: Float, val y: Float, val longPress: Boolean = false) : AgentCommand {
        override val signature: String get() = "click:${x.toInt()}:${y.toInt()}:$longPress"
    }

    data class DoubleClick(val x: Float, val y: Float) : AgentCommand {
        override val signature: String get() = "double:${x.toInt()}:${y.toInt()}"
    }

    data class Drag(val x1: Float, val y1: Float, val x2: Float, val y2: Float) : AgentCommand {
        override val signature: String get() = "drag:${x1.toInt()}:${y1.toInt()}:${x2.toInt()}:${y2.toInt()}"
    }

    data class Scroll(val x: Float, val y: Float, val dx: Float, val dy: Float) : AgentCommand {
        override val signature: String get() = "scroll:${x.toInt()}:${y.toInt()}:${dx.toInt()}:${dy.toInt()}"
    }

    data class TypeText(val text: String) : AgentCommand {
        override val signature: String get() = "type:$text"
    }

    data class PressKey(val key: String) : AgentCommand {
        override val signature: String get() = "press:${key.lowercase()}"
    }

    data object Back : AgentCommand {
        override val signature: String = "back"
    }

    data object Home : AgentCommand {
        override val signature: String = "home"
    }

    data object Apps : AgentCommand {
        override val signature: String = "apps"
    }

    data class Wait(val durationMs: Long) : AgentCommand {
        override val signature: String get() = "wait:$durationMs"
    }

    data class Say(val message: String) : AgentCommand {
        override val signature: String get() = "say:$message"
    }

    data class Done(val summary: String) : AgentCommand {
        override val signature: String get() = "done:$summary"
    }

    data class Fail(val reason: String) : AgentCommand {
        override val signature: String get() = "fail:$reason"
    }
}

class StreamLineBuffer {
    private val buffer = StringBuilder()

    fun pushDelta(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        buffer.append(delta)
        val lines = mutableListOf<String>()
        while (true) {
            val nl = buffer.indexOf('\n')
            if (nl < 0) break
            val line = buffer.substring(0, nl).trimEnd('\r')
            buffer.delete(0, nl + 1)
            lines.add(line)
        }
        return lines
    }

    fun flush(skipPartialIfTruncated: Boolean): List<String> {
        if (buffer.isEmpty()) return emptyList()
        val trailing = buffer.toString().trim()
        buffer.setLength(0)
        return if (skipPartialIfTruncated || trailing.isEmpty()) emptyList() else listOf(trailing)
    }
}

object CommandParser {
    private val LIST_PREFIX = Regex("""^(?:[-*]|\d+[.)])\s+""")

    fun scaleCoordinate(value: Float, space: CoordinateSpace, frameExtent: Int, screenExtent: Int): Float {
        if (screenExtent <= 0) return 0f
        val norm = when (space) {
            CoordinateSpace.NORM_1000 -> (value / 1000f).coerceIn(0f, 1f)
            CoordinateSpace.PIXEL -> {
                val denom = if (frameExtent > 0) frameExtent.toFloat() else screenExtent.toFloat()
                (value / denom).coerceIn(0f, 1f)
            }
        }
        return (norm * screenExtent).coerceIn(0f, (screenExtent - 1).coerceAtLeast(0).toFloat())
    }

    fun parseLine(rawLine: String): AgentCommand? {
        var line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("```") || line.startsWith("#") || line.startsWith("//")) {
            return null
        }
        line = LIST_PREFIX.replace(line, "").trim()
        if (line.isEmpty()) return null

        val firstSpace = line.indexOfFirst { it.isWhitespace() }
        val verb = (if (firstSpace < 0) line else line.substring(0, firstSpace)).lowercase()
        val rest = if (firstSpace < 0) "" else line.substring(firstSpace + 1).trim()

        return when (verb) {
            "move" -> {
                val nums = parseNumbers(rest, 2) ?: return null
                AgentCommand.Move(nums[0], nums[1])
            }
            "click", "tap" -> {
                val tokens = splitTokens(rest)
                if (tokens.size < 2) return null
                val x = tokens[0].toFloatOrNull() ?: return null
                val y = tokens[1].toFloatOrNull() ?: return null
                val mod = tokens.getOrNull(2)?.lowercase()
                when (mod) {
                    "x2", "double" -> AgentCommand.DoubleClick(x, y)
                    "right", "long", "long_press", "longpress" -> AgentCommand.Click(x, y, longPress = true)
                    else -> AgentCommand.Click(x, y, longPress = false)
                }
            }
            "double", "double_click", "doubleclick" -> {
                val nums = parseNumbers(rest, 2) ?: return null
                AgentCommand.DoubleClick(nums[0], nums[1])
            }
            "drag", "swipe" -> {
                val nums = parseNumbers(rest, 4) ?: return null
                AgentCommand.Drag(nums[0], nums[1], nums[2], nums[3])
            }
            "scroll" -> {
                val nums = parseNumbers(rest, 4) ?: return null
                AgentCommand.Scroll(nums[0], nums[1], nums[2], nums[3])
            }
            "type", "type_text" -> {
                val txt = parseStringArg(rest)
                if (txt.isEmpty()) null else AgentCommand.TypeText(txt)
            }
            "press", "press_key", "key" -> {
                val key = parseStringArg(rest).trim()
                when (key.lowercase()) {
                    "" -> null
                    "back", "browser_back", "browserback", "alt+left", "esc", "escape" -> AgentCommand.Back
                    "home" -> AgentCommand.Home
                    "apps", "all_apps", "spotlight", "launcher" -> AgentCommand.Apps
                    else -> AgentCommand.PressKey(key)
                }
            }
            "back" -> AgentCommand.Back
            "home" -> AgentCommand.Home
            "apps", "spotlight" -> AgentCommand.Apps
            "wait", "sleep" -> {
                val ms = rest.split(Regex("""\s+""")).firstOrNull()?.toLongOrNull() ?: 500L
                AgentCommand.Wait(ms.coerceIn(50L, 5_000L))
            }
            "say", "announce" -> {
                val msg = parseStringArg(rest).trim()
                if (msg.isEmpty()) null else AgentCommand.Say(msg)
            }
            "done", "finish" -> AgentCommand.Done(parseStringArg(rest).trim().ifEmpty { "Done" })
            "fail", "error" -> AgentCommand.Fail(parseStringArg(rest).trim().ifEmpty { "Could not complete the task" })
            else -> null
        }
    }

    private fun parseNumbers(input: String, expected: Int): List<Float>? {
        val parts = input.split(Regex("""[\s,]+""")).filter { it.isNotBlank() }
        if (parts.size < expected) return null
        val nums = mutableListOf<Float>()
        for (i in 0 until expected) {
            val value = parts[i].toFloatOrNull() ?: return null
            if (!value.isFinite()) return null
            nums.add(value)
        }
        return nums
    }

    private fun splitTokens(input: String): List<String> =
        input.split(Regex("""[\s,]+""")).filter { it.isNotBlank() }

    internal fun parseStringArg(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.length >= 2 &&
            ((trimmed.startsWith('"') && trimmed.endsWith('"')) ||
                (trimmed.startsWith('\'') && trimmed.endsWith('\'')))
        ) {
            val inner = trimmed.substring(1, trimmed.length - 1)
            return unescape(inner)
        }
        return unescape(trimmed)
    }

    private fun unescape(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                when (value[i + 1]) {
                    'n' -> { out.append('\n'); i += 2 }
                    't' -> { out.append('\t'); i += 2 }
                    'r' -> { out.append('\r'); i += 2 }
                    '"' -> { out.append('"'); i += 2 }
                    '\'' -> { out.append('\''); i += 2 }
                    '\\' -> { out.append('\\'); i += 2 }
                    else -> { out.append(c); i++ }
                }
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }
}
