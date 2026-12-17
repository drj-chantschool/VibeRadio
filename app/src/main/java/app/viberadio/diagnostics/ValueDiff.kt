package app.viberadio.diagnostics

/**
 * Says which field of a settings value changed, without knowing any settings: it reads the
 * `toString()` of two values (data classes print `Name(field=value, ...)`, lists `[a, b]`, maps
 * `{k=v}`), builds a tree and reports the leaves that differ as a dotted path, from and to.
 * `toString()` rather than reflection so it still works in the minified release build, where
 * field names are gone but a data class's printed names are string constants. Text it can't read
 * (a value holding commas or brackets of its own) falls back to the whole value as one change.
 * Pure.
 */
object ValueDiff {

    /** The differences between [before] and [after], as (path under [label], from, to). */
    fun changes(label: String, before: Any?, after: Any?): List<Triple<String, String, String>> {
        val out = mutableListOf<Triple<String, String, String>>()
        walk(label, parse(before.toString()), parse(after.toString()), out)
        return out
    }

    private sealed interface Node {
        val raw: String
    }

    private data class Leaf(override val raw: String) : Node

    /** An object's fields or a map's entries, by name. */
    private data class Keyed(override val raw: String, val fields: List<Pair<String, Node>>) : Node

    private data class Items(override val raw: String, val items: List<Node>) : Node

    private fun walk(path: String, a: Node?, b: Node?, out: MutableList<Triple<String, String, String>>) {
        if (a?.raw == b?.raw) return
        when {
            a is Keyed && b is Keyed -> {
                val names = (a.fields.map { it.first } + b.fields.map { it.first }).distinct()
                names.forEach { name ->
                    walk("$path.$name", a.fields.firstOrNull { it.first == name }?.second, b.fields.firstOrNull { it.first == name }?.second, out)
                }
            }
            a is Items && b is Items -> for (i in 0 until maxOf(a.items.size, b.items.size)) {
                walk("$path[$i]", a.items.getOrNull(i), b.items.getOrNull(i), out)
            }
            else -> out += Triple(path, a?.raw.orEmpty(), b?.raw.orEmpty())
        }
    }

    private fun parse(text: String): Node = try {
        Parser(text).run { value().also { check(i == text.length) } }
    } catch (e: RuntimeException) {
        Leaf(text)
    }

    private class Parser(val s: String) {
        var i = 0

        fun value(): Node {
            val start = i
            when (s.getOrNull(i)) {
                '[' -> {
                    i++
                    val items = mutableListOf<Node>()
                    if (s[i] != ']') {
                        do { items += value() } while (separator(']'))
                    }
                    expect(']')
                    return Items(s.substring(start, i), items)
                }
                '{' -> {
                    i++
                    val entries = mutableListOf<Pair<String, Node>>()
                    if (s[i] != '}') {
                        do { entries += entry() } while (separator('}'))
                    }
                    expect('}')
                    return Keyed(s.substring(start, i), entries)
                }
            }
            while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_' || s[i] == '.' || s[i] == '$')) i++
            if (s.getOrNull(i) == '(' && i > start) {
                i++
                val fields = mutableListOf<Pair<String, Node>>()
                if (s[i] != ')') {
                    do { fields += entry() } while (separator(')'))
                }
                expect(')')
                return Keyed(s.substring(start, i), fields)
            }
            i = start
            while (i < s.length && s[i] !in ",)]}") i++
            return Leaf(s.substring(start, i))
        }

        private fun entry(): Pair<String, Node> {
            val start = i
            while (s[i] != '=') {
                check(s[i].isLetterOrDigit() || s[i] in "_.$- ")
                i++
            }
            val name = s.substring(start, i)
            i++
            return name to value()
        }

        /** Consumes ", " and returns true, or leaves the closing [close] and returns false. */
        private fun separator(close: Char): Boolean {
            if (s[i] == close) return false
            check(s.startsWith(", ", i))
            i += 2
            return true
        }

        private fun expect(c: Char) {
            check(s[i] == c)
            i++
        }
    }
}
