package com.shilapi.xcertplay.btprobe

import java.io.File

/** Small appends on the protocol path; occasional bounded compaction uses atomic replacement. */
internal class ProbeReportStore(private val file: File, private val characterLimit: Int = 131_072,
                                private val compactAtBytes: Long = 384 * 1024L) {
    private var cached: String? = null

    @Synchronized fun read(): String = cached ?: (if (file.exists()) file.readText() else "")
        .takeLast(characterLimit).also { cached = it }

    @Synchronized fun clear() {
        file.parentFile?.mkdirs()
        replace("")
        cached = ""
    }

    @Synchronized fun replaceContent(content: String) {
        val bounded = content.takeLast(characterLimit)
        file.parentFile?.mkdirs()
        replace(bounded)
        cached = bounded
    }

    @Synchronized fun append(entry: String): String {
        val content = (read() + entry).takeLast(characterLimit)
        file.parentFile?.mkdirs()
        if (file.length() + entry.toByteArray(Charsets.UTF_8).size > compactAtBytes) replace(content)
        else file.appendText(entry)
        cached = content
        return content
    }

    private fun replace(content: String) {
        val temporary = File(file.path + ".tmp")
        try {
            temporary.writeText(content)
            check(temporary.renameTo(file)) { "无法替换测试报告" }
        } finally { temporary.delete() }
    }
}
