package app.tekit.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RecordFormatTest {
    @Serializable
    private data class Sample(val version: Int, val name: String, val count: Int)

    /** Version 1 had `title`; version 2 renamed it to `name`; version 3 added `count`. */
    private val format = RecordFormat(
        name = "sample.json",
        current = 3,
        serializer = Sample.serializer(),
        upgrades = mapOf(
            1 to { old ->
                JsonObject(
                    mapOf("version" to JsonPrimitive(2), "name" to old.getValue("title")),
                )
            },
            2 to { old -> JsonObject(old + mapOf("version" to JsonPrimitive(3), "count" to JsonPrimitive(0))) },
        ),
    )

    @Test
    fun `a current record decodes strictly`() {
        val stored = format.decode("""{"version":3,"name":"a","count":2}""")
        assertEquals(StoredRecord.Current(Sample(3, "a", 2)), stored)
        assertThrows(RpcException::class.java) {
            format.decode("""{"version":3,"name":"a","count":2,"extra":true}""")
        }
    }

    @Test
    fun `an older record is upgraded step by step and keeps its original text`() {
        val original = """{"version":1,"title":"a"}"""
        val stored = format.decode(original)
        assertEquals(StoredRecord.Upgraded(Sample(3, "a", 0), from = 1, original = original), stored)
    }

    @Test
    fun `a newer record is reported, not decoded`() {
        assertEquals(StoredRecord.Newer(4), format.decode("""{"version":4,"anything":[]}"""))
    }

    @Test
    fun `records without an integer version are corrupt`() {
        for (text in listOf("[]", "{}", """{"version":"3"}""", """{"version":0}""", "not json")) {
            val failure = assertThrows(RpcException::class.java) { format.decode(text) }
            assertEquals(text, ErrorCode.BAD_REQUEST, failure.code)
        }
    }

    @Test
    fun `a missing upgrade step is reported`() {
        val gap = RecordFormat("gap.json", 3, Sample.serializer(), mapOf(2 to { it }))
        assertThrows(RpcException::class.java) { gap.decode("""{"version":1,"title":"a"}""") }
    }

    @Test
    fun `encode writes the record with a trailing newline`() {
        assertEquals("""{"version":3,"name":"a","count":1}""" + "\n", format.encode(Sample(3, "a", 1)))
    }
}
