package com.hudack.crew.kit.voice

/**
 * Finds the agent a spoken name means, by share/voice/SPEC.md's "Matching spoken names"
 * rules (and tested against share/voice/cases.json).
 */
object NameMatcher {
    data class Candidate(
        val id: String,
        val name: String,
        /** The folder, as shown (`~/Work/crew`); its last part counts. */
        val folder: String,
        val computer: String,
    )

    sealed class Result {
        data class Agent(val id: String) : Result()
        data class Ambiguous(val ids: List<String>) : Result()
        data object None : Result()
    }

    /** Lowercase; drop leading "the " and trailing " agent"; strip spaces, hyphens, underscores and dots. */
    fun normalize(spoken: String): String {
        var text = spoken.lowercase().trim()
        if (text.startsWith("the ")) text = text.removePrefix("the ")
        if (text.endsWith(" agent")) text = text.removeSuffix(" agent")
        return text.filter { it !in " -_.\t" }
    }

    fun basename(folder: String): String {
        var path = folder
        while (path.length > 1 && path.endsWith('/')) path = path.dropLast(1)
        val slash = path.lastIndexOf('/')
        return if (slash >= 0) path.substring(slash + 1) else path
    }

    fun match(spoken: String, candidates: List<Candidate>): Result {
        val trimmed = spoken.trim()
        if (trimmed.isEmpty()) return Result.None

        // 1. Exact id.
        val exact = candidates.filter { it.id == trimmed }
        if (exact.isNotEmpty()) return toResult(exact)

        // 2. name@computer or name on computer.
        splitComputer(trimmed)?.let { (name, computer) ->
            val computerKey = normalize(computer)
            val there = candidates.filter { normalize(it.computer) == computerKey }
            if (there.isNotEmpty()) {
                val hits = byName(name, there)
                if (hits.isNotEmpty()) return toResult(hits)
            }
        }

        // 3–5.
        val hits = byName(trimmed, candidates)
        return if (hits.isEmpty()) Result.None else toResult(hits)
    }

    private fun toResult(hits: List<Candidate>): Result =
        if (hits.size == 1) Result.Agent(hits[0].id) else Result.Ambiguous(hits.map { it.id })

    private fun splitComputer(spoken: String): Pair<String, String>? {
        val at = spoken.lastIndexOf('@')
        if (at > 0 && at < spoken.lastIndex) {
            return spoken.substring(0, at) to spoken.substring(at + 1)
        }
        val onIdx = spoken.lowercase().lastIndexOf(" on ")
        if (onIdx > 0 && onIdx + 4 < spoken.length) {
            return spoken.substring(0, onIdx) to spoken.substring(onIdx + 4)
        }
        return null
    }

    private fun byName(spoken: String, candidates: List<Candidate>): List<Candidate> {
        val key = normalize(spoken)
        if (key.isEmpty()) return emptyList()
        val pairs = candidates.map { it to listOf(normalize(it.name), normalize(basename(it.folder))) }

        // 3. Normalized equality.
        val equal = pairs.filter { (_, keys) -> key in keys }.map { it.first }
        if (equal.isNotEmpty()) return equal

        // 4. Trailing 's' dropped on either side.
        val stem = dropS(key)
        val plural = pairs.filter { (_, keys) -> keys.any { dropS(it) == stem } }.map { it.first }
        if (plural.isNotEmpty()) return plural

        // 5. Levenshtein distance <= 2 (length >= 5) or <= 1 (shorter).
        val limit = if (key.length >= 5) 2 else 1
        return pairs.filter { (_, keys) -> keys.any { it.isNotEmpty() && distance(key, it) <= limit } }.map { it.first }
    }

    private fun dropS(text: String): String =
        if (text.length > 1 && text.endsWith('s')) text.dropLast(1) else text

    internal fun distance(a: String, b: String): Int {
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }
}

/**
 * Detects instructions or prompts that could lose work, so the supervisor reads them back
 * first (share/voice/SPEC.md "Destructive", tested against share/voice/cases.json).
 */
object Destructive {
    private val patterns: List<Regex> = listOf(
        """\brm\s+(?:[^;&|\n]*\s)?(?:-[a-z]*[rf][a-z]*|--recursive|--force)\b""",
        """\bpush\b[^;&|\n]*\s(?:--force(?:-with-lease)?|-f|--mirror|--delete)\b""",
        """\bpush\b[^;&|\n]*\s\+\S""",
        """\breset\s+(?:[^;&|\n]*\s)?--hard\b""",
        """\bclean\s+(?:[^;&|\n]*\s)?-[a-z]*f""",
        """\bdrop\s+(?:table|database|schema|collection|index)\b""",
        """\b(?:kubectl|terraform|helm|tofu|pulumi|gcloud|aws|az|docker|podman|fly|flyctl)\b[^\n]*\b(?:delete|destroy|rm|prune|purge)\b""",
        """\bdelete\s+from\b""",
        """\btruncate\b""",
        """^\W*(?:[a-z]+\()?\s*(?:delete|destroy|truncate|wipe|erase)\b""",
        """\boverwrit(?:e|es|ing|ten)\b""",
        """\b(?:npm|pnpm|yarn|cargo|gem|poetry|uv)\s+publish\b""",
        """\btwine\s+upload\b""",
        """\bdd\s+[^\n]*\bof=""",
        """\bmkfs\b""",
        """\bshred\b""",
        """\bbranch\s+(?:[^;&|\n]*\s)?(?:-[a-z]*d\b|--delete\b)""",
    ).map { Regex(it, setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)) }

    fun isDestructive(text: String): Boolean = patterns.any { it.containsMatchIn(text) }
}
