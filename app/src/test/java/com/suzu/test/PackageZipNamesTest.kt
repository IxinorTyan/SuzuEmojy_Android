package com.suzu.test

import com.suzu.test.ui.export.PackageZipNames
import org.junit.Assert.assertEquals
import org.junit.Test

class PackageZipNamesTest {
    @Test fun preservesNamesAndNumbersCollisionsWithoutReplacing() {
        val names = PackageZipNames(listOf("B.zip", "b_1.ZIP", "C_1.zip"))

        assertEquals("b_2.zip", names.next("b"))
        assertEquals("C.zip", names.next("C"))
        assertEquals("C_2.zip", names.next("C"))
        assertEquals("中文 表情.zip", names.next("中文 表情"))
    }

    @Test fun namesArePortableAndLongEmojiNamesStayValid() {
        val names = PackageZipNames(emptyList())

        assertEquals("a_b.zip", names.next("a/b"))
        assertEquals("a_b_1.zip", names.next("a:b"))
        assertEquals("_CON.txt.zip", names.next("CON.txt"))
        assertEquals("package.zip", names.next(".."))
        assertEquals("🙂".repeat(60) + ".zip", names.next("🙂".repeat(100)))
    }
}
