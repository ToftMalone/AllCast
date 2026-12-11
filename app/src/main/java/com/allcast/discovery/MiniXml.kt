package com.allcast.discovery

/** An XML element: local name (prefix dropped), attributes, child elements and its own text. */
class XmlElement(
    val name: String,
    val attributes: Map<String, String>,
    val children: List<XmlElement>,
    val text: String,
) {
    fun child(local: String): XmlElement? = children.firstOrNull { it.name == local }

    fun childrenNamed(local: String): List<XmlElement> = children.filter { it.name == local }

    /** Trimmed text of the first child named [local], null when absent or empty. */
    fun childText(local: String): String? = child(local)?.text?.trim()?.takeIf { it.isNotEmpty() }

    /** This element and all below it, depth first. */
    fun descendants(): Sequence<XmlElement> = sequence {
        yield(this@XmlElement)
        for (c in children) yieldAll(c.descendants())
    }
}

/**
 * A small, safe XML reader for UPnP descriptions and SOAP replies: elements, attributes, text, CDATA. The DOCTYPE is
 * skipped whole, so no entity is ever declared or fetched (no external entities, no entity expansion); only the five
 * predefined entities and character references are decoded, any other `&name;` stays as written. Tolerant of what
 * TVs send (unclosed elements, stray closing tags). Returns null rather than throwing.
 */
object MiniXml {
    private const val MAX_DEPTH = 64
    private const val MAX_LENGTH = 1 shl 20

    private class Builder(val name: String, val attributes: Map<String, String>) {
        val children = ArrayList<XmlElement>()
        val text = StringBuilder()
        fun build() = XmlElement(name, attributes, children, text.toString())
    }

    fun parse(xml: String): XmlElement? = try {
        if (xml.length > MAX_LENGTH) null else Parser(xml).run()
    } catch (_: Exception) {
        null
    }

    private fun local(qName: String) = qName.substringAfter(':')

    private class Parser(val s: String) {
        var i = 0
        val stack = ArrayList<Builder>()
        var root: XmlElement? = null

        fun run(): XmlElement? {
            while (i < s.length && root == null) {
                val lt = s.indexOf('<', i)
                if (lt < 0) {
                    text(s.substring(i)); i = s.length; break
                }
                if (lt > i) text(s.substring(i, lt))
                i = lt
                when {
                    s.startsWith("<?", i) -> i = after("?>")
                    s.startsWith("<!--", i) -> i = after("-->")
                    s.startsWith("<![CDATA[", i) -> {
                        val end = s.indexOf("]]>", i + 9).let { if (it < 0) s.length else it }
                        stack.lastOrNull()?.text?.append(s, i + 9, end)
                        i = (end + 3).coerceAtMost(s.length)
                    }
                    s.startsWith("<!", i) -> skipDeclaration()
                    s.startsWith("</", i) -> close()
                    else -> open()
                }
            }
            while (root == null && stack.isNotEmpty()) pop()
            return root
        }

        fun after(end: String): Int = s.indexOf(end, i).let { if (it < 0) s.length else it + end.length }

        /** `<!DOCTYPE …>` with its internal subset in brackets, never read. */
        fun skipDeclaration() {
            var depth = 0
            var quote: Char? = null
            i += 2
            while (i < s.length) {
                val c = s[i++]
                when {
                    quote != null -> if (c == quote) quote = null
                    c == '"' || c == '\'' -> quote = c
                    c == '[' -> depth++
                    c == ']' -> depth--
                    c == '>' && depth <= 0 -> return
                }
            }
        }

        fun text(t: String) {
            stack.lastOrNull()?.text?.append(decode(t))
        }

        fun pop() {
            val e = stack.removeAt(stack.size - 1).build()
            if (stack.isEmpty()) root = e else stack.last().children += e
        }

        fun close() {
            val end = s.indexOf('>', i).let { if (it < 0) s.length else it }
            val name = local(s.substring(i + 2, end).trim())
            i = (end + 1).coerceAtMost(s.length)
            val at = stack.indexOfLast { it.name == name }
            if (at < 0) return // stray closing tag
            while (stack.size > at) pop()
        }

        fun open() {
            i++
            val start = i
            while (i < s.length && !s[i].isWhitespace() && s[i] != '>' && s[i] != '/') i++
            val name = local(s.substring(start, i))
            val attrs = LinkedHashMap<String, String>()
            var selfClosing = false
            while (i < s.length) {
                while (i < s.length && s[i].isWhitespace()) i++
                if (i >= s.length) break
                if (s[i] == '>') { i++; break }
                if (s.startsWith("/>", i)) { selfClosing = true; i += 2; break }
                if (s[i] == '/') { i++; continue }
                val ks = i
                while (i < s.length && s[i] != '=' && !s[i].isWhitespace() && s[i] != '>' && s[i] != '/') i++
                val key = local(s.substring(ks, i))
                while (i < s.length && s[i].isWhitespace()) i++
                var value = ""
                if (i < s.length && s[i] == '=') {
                    i++
                    while (i < s.length && s[i].isWhitespace()) i++
                    if (i < s.length && (s[i] == '"' || s[i] == '\'')) {
                        val q = s[i++]
                        val e = s.indexOf(q, i).let { if (it < 0) s.length else it }
                        value = decode(s.substring(i, e))
                        i = (e + 1).coerceAtMost(s.length)
                    } else {
                        val vs = i
                        while (i < s.length && !s[i].isWhitespace() && s[i] != '>') i++
                        value = decode(s.substring(vs, i))
                    }
                }
                if (key.isNotEmpty()) attrs[key] = value
            }
            if (name.isEmpty()) return
            if (stack.size >= MAX_DEPTH) error("Too deep")
            stack += Builder(name, attrs)
            if (selfClosing) pop()
        }
    }

    /** The five predefined entities and character references; anything else is left as written. */
    fun decode(t: String): String {
        if ('&' !in t) return t
        val out = StringBuilder(t.length)
        var i = 0
        while (i < t.length) {
            val c = t[i]
            val semi = if (c == '&') t.indexOf(';', i) else -1
            if (semi < 0 || semi - i > 10) { out.append(c); i++; continue }
            val ent = t.substring(i + 1, semi)
            val rep: String? = when {
                ent == "lt" -> "<"
                ent == "gt" -> ">"
                ent == "amp" -> "&"
                ent == "quot" -> "\""
                ent == "apos" -> "'"
                ent.startsWith("#x") || ent.startsWith("#X") -> ent.substring(2).toIntOrNull(16)?.let(::codePoint)
                ent.startsWith("#") -> ent.substring(1).toIntOrNull()?.let(::codePoint)
                else -> null
            }
            if (rep == null) { out.append(c); i++ } else { out.append(rep); i = semi + 1 }
        }
        return out.toString()
    }

    private fun codePoint(cp: Int): String? =
        if (Character.isValidCodePoint(cp) && cp != 0) String(Character.toChars(cp)) else null
}
