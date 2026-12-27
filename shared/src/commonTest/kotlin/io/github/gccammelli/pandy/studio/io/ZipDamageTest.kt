// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.io

import io.github.gccammelli.pandy.zipStored
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What every platform's own ZIP reader has to refuse. */
class ZipDamageTest {
    private val file = zipStored(listOf("a.txt" to "one".encodeToByteArray(), "b.txt" to "three".encodeToByteArray(), "c.txt" to ByteArray(0)))
    private fun msg(bytes: ByteArray) = assertFailsWith<IllegalArgumentException> { Zip.read(bytes) }.message.orEmpty()
    private fun places(text: String) = file.indices.filter { i -> i + text.length <= file.size && text.indices.all { file[i + it] == text[it].code.toByte() } }
    private fun changed(at: List<Int>, to: Char) = file.copyOf().also { for (i in at) it[i] = to.code.toByte() }

    @Test fun aWholeArchiveIsRead() = assertEquals(mapOf("a.txt" to "one", "b.txt" to "three", "c.txt" to ""), Zip.read(file).mapValues { it.value.decodeToString() })

    @Test fun changedContentIsRefused() = assertTrue("b.txt is damaged" in msg(changed(places("three"), 'T')))

    @Test fun aNameThatAppearsTwiceIsRefused() = assertTrue("a.txt appears twice" in msg(changed(places("b.txt"), 'a')))

    @Test fun aNameThatDiffersBetweenTheHeadersIsRefused() = assertTrue("X.txt is damaged" in msg(changed(listOf(places("a.txt").last()), 'X')))
}
