package eu.kanade.tachiyomi.novelextension.en.lnori

import org.jsoup.Jsoup
import org.jsoup.nodes.Document

internal const val BOOK_URL = "https://lnori.com/book/1/test-series-vol-1"

internal fun fixture(name: String): String = object {}.javaClass.getResource("/lnori/$name")!!.readText()

internal fun bookDocument(html: String = fixture("book.html")): Document = Jsoup.parse(html, BOOK_URL)
