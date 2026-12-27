package com.vapk.desktop

import java.io.File
import java.io.IOException

object XrayProcess {
    fun start(
        configJson: String,
        configFile: File,
        logFile: File,
        assetDir: File = DesktopStore.assetDir(),
    ): Process {
        val bin = DesktopStore.xrayBin()
        if (!bin.isFile) throw IOException("未找到 Xray 内核：${bin.absolutePath}")
        configFile.parentFile?.mkdirs()
        logFile.parentFile?.mkdirs()
        configFile.writeText(configJson)
        val pb = ProcessBuilder(bin.absolutePath, "run", "-c", configFile.absolutePath)
        pb.directory(bin.parentFile ?: configFile.parentFile)
        pb.redirectErrorStream(true)
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
        val env = pb.environment()
        env["XRAY_LOCATION_ASSET"] = assetDir.absolutePath
        return pb.start()
    }

    fun stop(process: Process?) {
        if (process == null) return
        runCatching { process.destroy() }
        try {
            if (!process.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                runCatching { process.destroyForcibly() }
                // Wait for forcible termination so Windows can delete config/temp files promptly.
                runCatching { process.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS) }
            }
        } catch (_: Throwable) {
            runCatching { process.destroyForcibly() }
            runCatching { process.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS) }
        }
    }

    fun logTail(file: File, maxLines: Int = 12): String {
        if (!file.isFile) return ""
        return runCatching {
            file.readLines().takeLast(maxLines).joinToString("\n")
        }.getOrDefault("")
    }
}
