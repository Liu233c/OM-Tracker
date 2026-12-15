package com.liu233.omtracker

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** Only the tested arm64 build has a known ABI. Verify the entire file before opening either zip. */
internal object MimoBundle {
    private const val SHA256 = "38ddeb224b5beadd6ae788c5ff20d00213385b2bbb249889e9be16f0a1088383"
    private const val APK_SIZE = 774272357L
    private val libraries = listOf("libc++_shared", "libdMNN", "libopencv_world", "libdInfer", "libml_vot")
    fun dir(parent: File) = File(parent, "mimo-10006373")
    fun ready(parent: File) = File(dir(parent), ".ready").isFile

    @Synchronized
    fun install(parent: File, input: InputStream) {
        if (ready(parent)) return
        val staging = File(parent, "mimo-import")
        staging.deleteRecursively()
        check(staging.mkdirs()) { "无法创建模型目录" }
        try {
            val apk = File(staging, "input.apk")
            val hash = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(256 * 1024)
            var size = 0L
            apk.outputStream().use { output ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    size += n
                    require(size <= APK_SIZE) { "请选择原版 Mimo 2.13.0 安装包" }
                    hash.update(buffer, 0, n)
                    output.write(buffer, 0, n)
                }
            }
            val digest = hash.digest().joinToString("") { "%02x".format(it) }
            require(size == APK_SIZE && SHA256 == digest) {
                "文件校验不符，仅支持 Mimo 2.13.0（10006373）原版 APK"
            }
            ZipFile(apk).use { zip ->
                for (lib in libraries) {
                    val target = File(staging, "$lib.so")
                    val entry = requireNotNull(zip.getEntry("lib/arm64-v8a/$lib.so"))
                    zip.getInputStream(entry).use { src -> target.outputStream().use { src.copyTo(it) } }
                    check(target.setReadOnly())
                }
                val assets = requireNotNull(zip.getEntry("assets/DJI-Assets.zip"))
                ZipInputStream(zip.getInputStream(assets).buffered()).use { nested ->
                    while (true) {
                        val entry = nested.nextEntry ?: break
                        val path = entry.name
                        if (entry.isDirectory || !(path.startsWith("HG302/cfg/") ||
                                path.startsWith("HG302/model/"))) continue
                        val target = File(staging, path)
                        require(target.canonicalPath.startsWith(staging.canonicalPath + File.separator))
                        target.parentFile!!.mkdirs()
                        target.outputStream().use { nested.copyTo(it, buffer.size) }
                    }
                }
            }
            check(apk.delete())
            // The standalone om_tk runtime looks up the scene's files directly in cfg.
            val cfg = File(staging, "HG302/cfg")
            File(cfg, "om_tk").listFiles()!!.filter { it.isFile }.forEach { it.copyTo(File(cfg, it.name)) }
            File(cfg, "reid_sub_graph.prototxt.eng.enc").copyTo(File(cfg, "reid_sub_graph_om.prototxt.eng.enc"))
            File(staging, "HG302/model/model_cache").mkdirs()
            File(staging, "HG302/third_party").mkdirs()
            File(staging, ".ready").writeText(digest)
            check(staging.renameTo(dir(parent))) { "无法保存模型" }
        } finally {
            staging.deleteRecursively()
        }
    }
}
