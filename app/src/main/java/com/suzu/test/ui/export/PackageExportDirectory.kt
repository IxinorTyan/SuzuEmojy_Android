package com.suzu.test.ui.export

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.text.Normalizer
import java.util.Locale

internal class PackageExportDirectory(private val resolver: ContentResolver, tree: Uri) {
    private val folderId = DocumentsContract.getTreeDocumentId(tree)
    private val folder = DocumentsContract.buildDocumentUriUsingTree(tree, folderId)
    private val names = requireNotNull(resolver.query(
        DocumentsContract.buildChildDocumentsUriUsingTree(tree, folderId),
        arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null
    )) { "无法读取所选目录" }.use { cursor ->
        PackageZipNames(buildList { while (cursor.moveToNext()) add(cursor.getString(0)) })
    }

    fun create(category: String): Uri = requireNotNull(
        DocumentsContract.createDocument(resolver, folder, "application/zip", names.next(category))
    ) { "无法创建资源包：$category" }
}

internal class PackageZipNames(existingNames: Iterable<String>) {
    private val usedNames = existingNames.mapTo(mutableSetOf()) { it.lowercase(Locale.ROOT) }

    fun next(category: String): String {
        val normalized = Normalizer.normalize(category, Normalizer.Form.NFC).trim()
        val end = normalized.offsetByCodePoints(0, minOf(60, normalized.codePointCount(0, normalized.length)))
        val safe = invalidChars.replace(normalized.substring(0, end), "_").trimEnd(' ', '.').ifEmpty { "package" }
        val stem = if (deviceName.matches(safe.substringBefore('.').trimEnd(' '))) "_$safe" else safe
        var index = 0
        while (true) {
            val candidate = if (index == 0) "$stem.zip" else "${stem}_$index.zip"
            if (usedNames.add(candidate.lowercase(Locale.ROOT))) return candidate
            index++
        }
    }

    private companion object {
        val invalidChars = Regex("""[\p{Cc}\\/:*?"<>|]""")
        val deviceName = Regex("""CON|PRN|AUX|NUL|CONIN\$|CONOUT\$|COM[1-9¹²³]|LPT[1-9¹²³]""", RegexOption.IGNORE_CASE)
    }
}
