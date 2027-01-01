package com.eolentislabs.eolent.cli.db

/** The difference of two texts in the unified form that `git apply` reads. */
internal object UnifiedDiff {
    private const val CONTEXT = 3

    private data class Line(
        val mark: Char,
        val text: String,
        val old: Int,
        val new: Int,
    )

    /** The difference from [before] to [after]; empty when the lines are the same. */
    fun of(
        path: String,
        before: String,
        after: String,
    ): String {
        val lines = lines(split(before), split(after))
        val changed = lines.indices.filter { lines[it].mark != ' ' }
        if (changed.isEmpty()) return ""
        return buildString {
            append("--- a/$path\n+++ b/$path\n")
            var next = 0
            while (next < changed.size) {
                val first = changed[next]
                var last = first
                next++
                while (next < changed.size && changed[next] - last <= 2 * CONTEXT + 1) last = changed[next++]
                hunk(lines.subList(maxOf(0, first - CONTEXT), minOf(lines.size, last + CONTEXT + 1)))
            }
        }
    }

    private fun StringBuilder.hunk(hunk: List<Line>) {
        val old = hunk.count { it.mark != '+' }
        val new = hunk.count { it.mark != '-' }
        val oldStart = hunk.first().old + if (old == 0) 0 else 1
        val newStart = hunk.first().new + if (new == 0) 0 else 1
        append("@@ -$oldStart,$old +$newStart,$new @@\n")
        hunk.forEach { append(it.mark).append(it.text).append('\n') }
    }

    // Every line with its mark and the number of lines of each side before it, along the longest common subsequence.
    private fun lines(
        a: List<String>,
        b: List<String>,
    ): List<Line> {
        val common = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.indices.reversed()) {
            for (j in b.indices.reversed()) {
                common[i][j] = if (a[i] == b[j]) common[i + 1][j + 1] + 1 else maxOf(common[i + 1][j], common[i][j + 1])
            }
        }
        val lines = mutableListOf<Line>()
        var i = 0
        var j = 0
        while (i < a.size || j < b.size) {
            if (i < a.size && j < b.size && a[i] == b[j]) {
                lines += Line(' ', a[i], i++, j++)
            } else if (i < a.size && (j == b.size || common[i + 1][j] >= common[i][j + 1])) {
                lines += Line('-', a[i], i++, j)
            } else {
                lines += Line('+', b[j], i, j++)
            }
        }
        return lines
    }

    private fun split(text: String): List<String> {
        val lines = text.replace("\r\n", "\n").split('\n')
        return if (lines.last().isEmpty()) lines.dropLast(1) else lines
    }
}
