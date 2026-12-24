@file:Suppress("PackageDirectoryMismatch")
package org.json

/** android.jar has no working JSON on the host. This reads objects of text, true, false and further objects, and no more. */
class JSONObject private constructor(private val values: Map<String, Any>) {
    constructor(text: String) : this(Reader(text).read())

    fun keys(): Iterator<String> = values.keys.iterator()
    fun opt(name: String): Any? = values[name]
    fun optString(name: String): String = values[name] as? String ?: ""
    fun optJSONObject(name: String): JSONObject? = values[name] as? JSONObject

    private class Reader(private val text: String) {
        private var at = 0

        fun read(): Map<String, Any> = fields().also { require(at == text.length) { "More text after the object" } }

        private fun fields(): Map<String, Any> {
            val found = linkedMapOf<String, Any>()
            take('{')
            while (text[at] != '}') {
                if (found.isNotEmpty()) take(',')
                val name = quoted()
                take(':')
                found[name] = when {
                    text[at] == '{' -> JSONObject(fields())
                    text[at] == '"' -> quoted()
                    text.startsWith("true", at) -> true.also { at += 4 }
                    text.startsWith("false", at) -> false.also { at += 5 }
                    else -> error("Not read here: ${text.substring(at)}")
                }
            }
            take('}')
            return found
        }

        private fun quoted(): String {
            take('"')
            val from = at
            at = text.indexOf('"', from)
            return text.substring(from, at++)
        }

        private fun take(expected: Char) = require(text[at++] == expected) { "Expected $expected before ${text.substring(at)}" }
    }
}
