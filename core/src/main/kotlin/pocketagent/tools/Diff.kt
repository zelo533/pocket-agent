package pocketagent.tools

enum class Change { Same, Added, Removed, Gap }

data class DiffLine(val change: Change, val text: String, val oldNumber: Int? = null, val newNumber: Int? = null)

/** Line diff with [context] unchanged lines around each change. */
fun diffLines(old: String, new: String, context: Int = 3): List<DiffLine> {
    val a = if (old.isEmpty()) emptyList() else old.removeSuffix("\n").split("\n")
    val b = if (new.isEmpty()) emptyList() else new.removeSuffix("\n").split("\n")
    var head = 0
    while (head < a.size && head < b.size && a[head] == b[head]) head++
    var tail = 0
    while (tail < a.size - head && tail < b.size - head && a[a.size - 1 - tail] == b[b.size - 1 - tail]) tail++
    val x = a.subList(head, a.size - tail)
    val y = b.subList(head, b.size - tail)

    val all = ArrayList<DiffLine>()
    for (i in 0 until head) all += DiffLine(Change.Same, a[i], i + 1, i + 1)
    if (x.size.toLong() * y.size > 4_000_000) {
        // Too large for the table below: show it as one replaced block.
        x.forEachIndexed { i, s -> all += DiffLine(Change.Removed, s, oldNumber = head + i + 1) }
        y.forEachIndexed { i, s -> all += DiffLine(Change.Added, s, newNumber = head + i + 1) }
    } else {
        val lcs = Array(x.size + 1) { IntArray(y.size + 1) }
        for (i in x.indices.reversed()) for (j in y.indices.reversed())
            lcs[i][j] = if (x[i] == y[j]) lcs[i + 1][j + 1] + 1 else maxOf(lcs[i + 1][j], lcs[i][j + 1])
        var i = 0
        var j = 0
        while (i < x.size || j < y.size) when {
            i < x.size && j < y.size && x[i] == y[j] -> { all += DiffLine(Change.Same, x[i], head + i + 1, head + j + 1); i++; j++ }
            i < x.size && (j == y.size || lcs[i + 1][j] >= lcs[i][j + 1]) -> { all += DiffLine(Change.Removed, x[i], oldNumber = head + i + 1); i++ }
            else -> { all += DiffLine(Change.Added, y[j], newNumber = head + j + 1); j++ }
        }
    }
    for (k in 0 until tail) all += DiffLine(Change.Same, a[a.size - tail + k], a.size - tail + k + 1, b.size - tail + k + 1)

    val keep = BooleanArray(all.size)
    all.forEachIndexed { i, l ->
        if (l.change != Change.Same) for (k in maxOf(0, i - context)..minOf(all.lastIndex, i + context)) keep[k] = true
    }
    val out = ArrayList<DiffLine>()
    var skipped = false
    all.forEachIndexed { i, l ->
        if (keep[i]) {
            if (skipped && out.isNotEmpty()) out += DiffLine(Change.Gap, "")
            skipped = false
            out += l
        } else skipped = true
    }
    return out
}
