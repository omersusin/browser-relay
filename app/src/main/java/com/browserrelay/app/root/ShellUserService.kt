package com.browserrelay.app.root

import com.browserrelay.app.IShellService
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Runs inside Shizuku's app_process. It is not an Android Service: Shizuku
 * starts this class in a separate process with the UID of the Shizuku backend.
 * If Shizuku was started with root that UID is 0 and the normal root scripts
 * can run; with the ADB backend it is 2000.
 */
class ShellUserService : IShellService.Stub() {

    override fun exec(command: String): String {
        return try {
            val process = ProcessBuilder("/system/bin/sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { reader ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                var read: Int
                while (reader.read(buf).also { read = it } >= 0) {
                    if (read > 0) sb.append(buf, 0, read)
                    if (sb.length > 768_000) sb.delete(0, sb.length / 2)
                }
                sb.toString()
            }
            val finished = process.waitFor(600, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                "RELAY_EXIT:-1\nCommand timed out\n"
            } else {
                "RELAY_EXIT:${process.exitValue()}\n$output"
            }
        } catch (e: Exception) {
            "RELAY_EXIT:-1\n${e.message ?: "shell error"}\n"
        }
    }

    override fun destroy() {
        exitProcess(0)
    }
}
