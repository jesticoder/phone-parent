package com.phoneparent.webblock

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockListTest {

    @Test
    fun `an exact match is blocked`() {
        val list = BlockList(setOf("tiktok.com"))

        assertTrue(list.isBlocked("tiktok.com"))
    }

    @Test
    fun `a subdomain of a blocked domain is blocked`() {
        val list = BlockList(setOf("tiktok.com"))

        assertTrue(list.isBlocked("www.tiktok.com"))
        assertTrue(list.isBlocked("api.v2.tiktok.com"))
    }

    @Test
    fun `an unrelated domain is not blocked`() {
        val list = BlockList(setOf("tiktok.com"))

        assertFalse(list.isBlocked("example.com"))
    }

    @Test
    fun `a domain that merely contains the blocked one as a substring is not blocked`() {
        val list = BlockList(setOf("tiktok.com"))

        assertFalse(list.isBlocked("nottiktok.com"))
        assertFalse(list.isBlocked("tiktok.com.evil.example"))
    }

    @Test
    fun `matching is case-insensitive and ignores a trailing dot`() {
        val list = BlockList(setOf("TikTok.com"))

        assertTrue(list.isBlocked("WWW.TIKTOK.COM."))
    }

    @Test
    fun `an empty list blocks nothing`() {
        val list = BlockList(emptySet())

        assertFalse(list.isBlocked("tiktok.com"))
    }

    @Test
    fun `parse accepts newline, comma, and whitespace separated text`() {
        val list = BlockList.parse("tiktok.com, instagram.com\nyoutube.com  reddit.com")

        assertTrue(list.isBlocked("tiktok.com"))
        assertTrue(list.isBlocked("instagram.com"))
        assertTrue(list.isBlocked("youtube.com"))
        assertTrue(list.isBlocked("reddit.com"))
    }

    @Test
    fun `parse ignores blank entries`() {
        val list = BlockList.parse("tiktok.com\n\n\n  ")

        assertTrue(list.isBlocked("tiktok.com"))
    }
}
