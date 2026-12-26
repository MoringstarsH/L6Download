package com.flymeauto.shared

object GrantSafety {
    private val pkg = Regex("""[a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z][a-zA-Z0-9_]*)+""")
    private val cls = Regex("""\.?[a-zA-Z_$][a-zA-Z0-9_$]*(?:\.[a-zA-Z_$][a-zA-Z0-9_$]*)*""")
    fun component(value: String, owner: String? = null): Boolean {
        if (value.length !in 3..320 || value.count { it == '/' } != 1) return false
        val name = value.substringBefore('/')
        return name.length <= 160 && (owner == null || owner == name) &&
            pkg.matches(name) && cls.matches(value.substringAfter('/'))
    }

    fun list(value: String) = value.length in 1..4096 && value.split(':').all { component(it) }

    private fun expand(value: String) = value.replace("/.", "/" + value.substringBefore('/') + ".")

    fun append(owner: String, entry: String, key: String,
               get: (String) -> String?, put: (String, String) -> Boolean): Boolean {
        if (!component(entry, owner)) return false
        val old = get(key) ?: return false
        val entries = when {
            old == "null" -> mutableListOf()
            list(old) -> old.split(':').toMutableList()
            else -> return false
        }
        if (entries.none { expand(it) == expand(entry) }) entries.add(entry)
        val merged = entries.joinToString(":")
        if (!list(merged) || !put(key, merged)) return false
        fun verified(): Boolean {
            val current = get(key)?.takeIf(::list) ?: return false
            return current.split(':').map(::expand).toSet().containsAll(entries.map(::expand))
        }
        if (!verified()) return false
        return key != "enabled_accessibility_services" ||
            (put("accessibility_enabled", "1") && get("accessibility_enabled") == "1" && verified())
    }

    private val user = Regex("""User (\d+):(?:\s.*)?""")
    fun granted(dump: String, permission: String): Boolean {
        var userIndent = -1
        var owner: String? = null
        var sectionIndent = -1
        for (line in dump.lineSequence().filter { it.isNotBlank() }) {
            val text = line.trim()
            val indent = line.indexOfFirst { !it.isWhitespace() }
            if (indent <= userIndent) owner = null
            if (indent <= sectionIndent) sectionIndent = -1
            if (text.startsWith("User ")) {
                userIndent = indent
                owner = user.matchEntire(text)?.groupValues?.get(1) ?: "unknown"
                sectionIndent = -1
            }
            if ((owner == null && text == "install permissions:") ||
                (owner == "0" && text == "runtime permissions:")) sectionIndent = indent
            if (sectionIndent >= 0 && text.substringBefore(':') == permission &&
                text.substringAfter(':').trim().substringBefore(',').trim() == "granted=true") return true
        }
        return false
    }
}
