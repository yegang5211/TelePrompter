package com.example.teleprompter.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * 简单的本地文稿存储：以 JSON 文件保存在 app 私有目录。
 * 不依赖额外数据库，轻量且便于备份迁移。
 */
class ScriptStore(context: Context) {
    private val file = File(context.filesDir, "scripts.json")

    fun loadAll(): List<Script> {
        if (!file.exists()) return defaultScripts().also { saveAll(it) }
        return try {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Script(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    title = o.optString("title", "未命名文稿"),
                    content = o.optString("content", ""),
                    createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                    updatedAt = o.optLong("updatedAt", System.currentTimeMillis())
                )
            }
        } catch (e: Exception) {
            defaultScripts()
        }
    }

    fun saveAll(scripts: List<Script>) {
        val arr = JSONArray()
        scripts.forEach { s ->
            val o = JSONObject().apply {
                put("id", s.id)
                put("title", s.title)
                put("content", s.content)
                put("createdAt", s.createdAt)
                put("updatedAt", s.updatedAt)
            }
            arr.put(o)
        }
        file.writeText(arr.toString(), Charsets.UTF_8)
    }

    fun upsert(script: Script) {
        val list = loadAll().toMutableList()
        val idx = list.indexOfFirst { it.id == script.id }
        if (idx >= 0) list[idx] = script else list.add(0, script)
        saveAll(list)
    }

    fun delete(id: String) {
        saveAll(loadAll().filterNot { it.id == id })
    }

    fun create(title: String, content: String): Script {
        val s = Script(
            id = UUID.randomUUID().toString(),
            title = title.ifBlank { "未命名文稿" },
            content = content
        )
        upsert(s)
        return s
    }

    private fun defaultScripts(): List<Script> = listOf(
        Script(
            id = UUID.randomUUID().toString(),
            title = "示例：产品介绍口播",
            content = "大家好，欢迎来到今天的分享。今天我们要介绍的是一款非常实用的随行提词工具。" +
                "它可以根据你的语速自动滚动文稿，让你在录制口播视频的时候再也不会忘词。" +
                "接下来，我们来看一看它到底是怎么工作的。"
        )
    )
}
