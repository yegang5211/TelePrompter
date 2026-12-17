package com.example.teleprompter.data

import android.content.Context
import android.net.Uri
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 通过系统文件选择器（SAF）导入文稿：支持 .txt / .md 纯文本与 .docx。
 */
object FileImporter {

    fun import(context: Context, uri: Uri): Result<ImportedDoc> = runCatching {
        val name = queryName(context, uri) ?: "导入文稿"
        val lower = name.lowercase()
        val text = when {
            lower.endsWith(".docx") -> readDocx(context, uri)
            else -> readPlainText(context, uri)
        }
        val title = name
            .removeSuffix(".docx").removeSuffix(".txt").removeSuffix(".md")
            .ifBlank { "导入文稿" }
        ImportedDoc(title = title, content = text)
    }

    data class ImportedDoc(val title: String, val content: String)

    private fun queryName(context: Context, uri: Uri): String? {
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) return c.getString(idx)
        }
        return null
    }

    private fun readPlainText(context: Context, uri: Uri): String {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("无法打开文件")
        return stream.use { input ->
            BufferedReader(InputStreamReader(input, Charsets.UTF_8)).useLines { lines ->
                lines.joinToString("\n")
            }
        }
    }

    /** docx 本质是 zip，正文在 word/document.xml 中，提取所有 w:t 文本节点。 */
    private fun readDocx(context: Context, uri: Uri): String {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("无法打开 docx 文件")
        val xmlBytes = ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name == "word/document.xml") {
                    return@use zip.readBytes()
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
            throw IllegalArgumentException("docx 中未找到正文 document.xml")
        }
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(xmlBytes.inputStream())
        val nodes = doc.getElementsByTagName("w:t")
        val sb = StringBuilder()
        for (i in 0 until nodes.length) {
            sb.append(nodes.item(i).textContent)
        }
        // 段落边界已在 w:p 中，这里简单按句号还原换行，避免长文本拥挤
        return sb.toString()
            .replace("。", "。\n")
            .replace("！", "！\n")
            .replace("？", "？\n")
            .trim()
    }
}
