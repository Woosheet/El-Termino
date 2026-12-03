package dev.eltermino.app.agent

/**
 * The lines that change from [before] to [after], as `-` and `+` lines with [context] lines
 * around each change and `@@` before each block, like `diff -u` without the file names. Files too
 * big to compare line by line get a one-line summary instead.
 */
fun lineDiff(before: String, after: String, context: Int = 3, maxCells: Long = 4_000_000): String {
    val a = before.split('\n')
    val b = after.split('\n')
    if (before == after) return "(nessuna modifica)"
    // Common head and tail first: most edits touch a few lines of a long file.
    var start = 0
    while (start < a.size && start < b.size && a[start] == b[start]) start++
    var endA = a.size
    var endB = b.size
    while (endA > start && endB > start && a[endA - 1] == b[endB - 1]) {
        endA--
        endB--
    }
    val midA = a.subList(start, endA)
    val midB = b.subList(start, endB)
    if (midA.size.toLong() * midB.size > maxCells) {
        return "(troppe righe da confrontare: ${a.size} righe prima, ${b.size} dopo)"
    }
    // Longest common subsequence of the middle part.
    val lcs = Array(midA.size + 1) { IntArray(midB.size + 1) }
    for (i in midA.size - 1 downTo 0) for (j in midB.size - 1 downTo 0) {
        lcs[i][j] = if (midA[i] == midB[j]) lcs[i + 1][j + 1] + 1 else maxOf(lcs[i + 1][j], lcs[i][j + 1])
    }
    // Every line with its kind: ' ' kept, '-' removed, '+' added; and its line numbers.
    class Op(val kind: Char, val text: String, val lineA: Int, val lineB: Int)
    val ops = mutableListOf<Op>()
    for (k in 0 until start) ops += Op(' ', a[k], k, k)
    var i = 0
    var j = 0
    while (i < midA.size || j < midB.size) {
        when {
            i < midA.size && j < midB.size && midA[i] == midB[j] -> { ops += Op(' ', midA[i], start + i, start + j); i++; j++ }
            // Removals before additions, as diff -u shows them.
            i < midA.size && (j == midB.size || lcs[i + 1][j] >= lcs[i][j + 1]) -> { ops += Op('-', midA[i], start + i, start + j); i++ }
            else -> { ops += Op('+', midB[j], start + i, start + j); j++ }
        }
    }
    for (k in 0 until a.size - endA) ops += Op(' ', a[endA + k], endA + k, endB + k)

    val changed = ops.indices.filter { ops[it].kind != ' ' }
    return buildString {
        var index = 0
        while (index < changed.size) {
            val from = maxOf(0, changed[index] - context)
            var to = minOf(ops.size - 1, changed[index] + context)
            while (index + 1 < changed.size && changed[index + 1] - context <= to + 1) {
                index++
                to = minOf(ops.size - 1, changed[index] + context)
            }
            if (isNotEmpty()) append('\n')
            append("@@ riga ${ops[from].lineA + 1} @@")
            for (k in from..to) append('\n').append(ops[k].kind).append(ops[k].text)
            index++
        }
    }
}
