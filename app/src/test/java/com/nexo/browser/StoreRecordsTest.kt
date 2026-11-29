package com.nexo.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StoreRecordsTest {
    @Test fun aDamagedHistoryEntryDoesNotEraseTheRestOfTheHistory() {
        val raw = """[
            {"url":"https://a.test/","title":"A","timestamp":1},
            "dañado",
            null,
            {"url":"https://b.test/","title":"B","timestamp":2}
        ]"""
        val entries = HistoryStore.parse(raw)
        assertEquals(listOf("https://a.test/", "https://b.test/"), entries.map { it.url })
    }

    @Test fun unreadableHistoryJsonIsEmptyAndNonWebEntriesAreDropped() {
        assertTrue(HistoryStore.parse("no es json").isEmpty())
        val entries = HistoryStore.parse("""[{"url":"file:///sdcard/x"},{"url":"https://c.test/?token=abc"}]""")
        assertEquals(1, entries.size)
        assertTrue("token" !in entries.single().url)
    }

    @Test fun aDamagedDownloadRecordDoesNotEraseTheList() {
        val raw = """[
            {"id":"1","fileName":"a.pdf","filePath":"/x/a.pdf","size":10,"timestamp":5},
            42,
            {"id":"2","fileName":"b.zip","filePath":"/x/b.zip","size":20,"timestamp":6}
        ]"""
        val entries = DownloadRecords.parse(raw)
        assertEquals(listOf("1", "2"), entries.map { it.id })
        assertEquals(20L, entries[1].size)
        assertTrue(DownloadRecords.parse("{").isEmpty())
    }
}
