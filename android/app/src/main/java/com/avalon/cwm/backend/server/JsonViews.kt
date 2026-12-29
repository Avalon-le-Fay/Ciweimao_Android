package com.avalon.cwm.backend.server

import com.avalon.cwm.backend.core.LibraryBookSummary
import com.avalon.cwm.backend.core.LocalBookSummary
import com.avalon.cwm.backend.core.OutputSummary
import com.avalon.cwm.backend.local.CacheRepository
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONObject.withCache(cache: CacheRepository): JSONObject {
    val snapshot = cache.snapshot()
    return put("cache_revision", snapshot.revision)
        .put("source_mode", snapshot.mode)
        .put("cache_source_delete", snapshot.deleteSource)
        .put("cache_read_paths", snapshot.readPaths ?: JSONObject.NULL)
        .put("cache_source_paths", snapshot.source?.resolved() ?: JSONObject.NULL)
        .put("cache_source_ids", JSONArray(snapshot.sourceIds))
        .put("local", localBooksJson(snapshot.local))
        .put("library", libraryBooksJson(snapshot.library))
}

fun localBooksJson(values: Iterable<LocalBookSummary>): JSONArray = JSONArray(
    values.map { value ->
        JSONObject()
            .put("id", value.id)
            .put("name", value.name)
            .put("author", value.author)
            .put("cover", value.cover)
            .put("chapters_cached", value.chaptersCached)
            .put("chapters_paired", value.chaptersPaired)
            .put("unknown", value.unknown)
    },
)

fun libraryBooksJson(values: Iterable<LibraryBookSummary>): JSONArray = JSONArray(
    values.map { value ->
        JSONObject()
            .put("id", value.id)
            .put("name", value.name)
            .put("author", value.author)
            .put("cover", value.cover)
    },
)

fun outputsJson(values: Iterable<OutputSummary>): JSONArray = JSONArray(
    values.map { value ->
        JSONObject()
            .put("name", value.name)
            .put("size", value.size)
            .put("type", value.type)
            .put("mtime", value.mtime)
            .put("version", value.version)
    },
)

fun jsonArrayValues(array: JSONArray?): List<Any?> {
    if (array == null) return emptyList()
    return buildList {
        for (index in 0 until array.length()) add(array.opt(index))
    }
}
