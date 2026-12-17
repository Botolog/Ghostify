package xyz.botolog.ghostify.mstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SimpleJsonTest {

    @Test
    fun parsesNestedObjectsArraysAndLiterals() {
        val parsed = SimpleJson.parse(
            """{"name":"x","items":[1,2.5,true,false,null],"nested":{"k":"v"}}""",
        ) as Map<*, *>

        assertEquals("x", parsed["name"])
        val items = parsed["items"] as List<*>
        assertEquals(1L, items[0])
        assertEquals(2.5, items[1])
        assertEquals(true, items[2])
        assertEquals(false, items[3])
        assertNull(items[4])
        assertEquals("v", (parsed["nested"] as Map<*, *>)["k"])
    }

    @Test
    fun parsesEscapesAndUnicode() {
        val json = "{\"t\":\"a\\\"b\\\\c\\n\\t\\u0041\"}"
        val parsed = SimpleJson.parse(json) as Map<*, *>

        assertEquals("a\"b\\c\n\tA", parsed["t"])
    }

    @Test
    fun stringifyRoundTripsSpecialCharacters() {
        val original = linkedMapOf(
            "quote" to "he said \"hi\"",
            "path" to "C:\\Music\\a.mp3",
            "lines" to "a\nb\tc",
            "value" to null,
            "ok" to true,
            "count" to 7,
            "list" to listOf("a", 2),
        )

        val json = SimpleJson.stringify(original)
        val parsed = SimpleJson.parse(json) as Map<*, *>

        assertEquals(original["quote"], parsed["quote"])
        assertEquals(original["path"], parsed["path"])
        assertEquals(original["lines"], parsed["lines"])
        assertNull(parsed["value"])
        assertEquals(true, parsed["ok"])
        assertEquals(7L, parsed["count"])
        assertEquals(listOf("a", 2L), parsed["list"])
    }

    @Test
    fun rejectsMalformedDocuments() {
        assertThrows(SimpleJson.ParseException::class.java) { SimpleJson.parse("{") }
        assertThrows(SimpleJson.ParseException::class.java) { SimpleJson.parse("\"unterminated") }
        assertThrows(SimpleJson.ParseException::class.java) { SimpleJson.parse("[1,]") }
        assertThrows(SimpleJson.ParseException::class.java) { SimpleJson.parse("{\"a\":1} trailing") }
    }

    @Test
    fun handlesEmptyContainers() {
        assertTrue((SimpleJson.parse("{}") as Map<*, *>).isEmpty())
        assertTrue((SimpleJson.parse("[]") as List<*>).isEmpty())
        assertEquals("[]", SimpleJson.stringify(emptyList<Any>()))
        assertEquals("{}", SimpleJson.stringify(emptyMap<String, Any>()))
    }
}
