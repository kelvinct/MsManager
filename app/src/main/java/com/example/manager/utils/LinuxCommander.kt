package com.example.manager.utils

import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

object LinuxCommander {
    private const val TAG = "MS_COMMANDER"

    suspend fun executeWithResult(command: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        // 依序嘗試不同的 su 提權方式：
        // 1. su -mm (Magisk / KernelSU 通用的全局掛載命名空間參數，直接解決 nsenter 問題)
        // 2. su --mount-master (部分版本支援的完整參數)
        // 3. 普通 su (兜底)
        val suVariants = listOf(
            arrayOf("su", "-mm"),
            arrayOf("su")
        )
        var lastOutput = ""

        for (suCmd in suVariants) {
            try {
                Log.d(TAG, "嘗試使用提權方式: ${suCmd.joinToString(" ")}")
                val process = ProcessBuilder(*suCmd)
                    .redirectErrorStream(true)
                    .start()

                // 透過標準輸入 (stdin) 寫入多行腳本，完全避免單引號/雙引號嵌套錯誤
                DataOutputStream(process.outputStream).use { os ->
                    os.writeBytes("$command\n")
                    os.writeBytes("exit\n")
                    os.flush()
                }

                val output = StringBuilder()
                val finished = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    process.waitFor(30, TimeUnit.SECONDS)
                } else {
                    process.waitFor()
                    true
                }

                if (finished) {
                    BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            output.append(line).append("\n")
                        }
                    }
                    val exitCode = process.exitValue()
                    lastOutput = output.toString()

                    // 只有真正執行成功 (exitCode == 0) 才回傳，否則繼續嘗試下一個方案
                    if (exitCode == 0) {
                        Log.d(TAG, "執行成功 (${suCmd.joinToString(" ")}): $lastOutput")
                        return@withContext Pair(true, lastOutput)
                    } else {
                        Log.w(TAG, "執行失敗 (退出碼 $exitCode): $lastOutput")
                    }
                } else {
                    process.destroy()
                    lastOutput = "Error: Command timed out.\n$output"
                }
            } catch (e: Exception) {
                Log.w(TAG, "啟動異常 (${suCmd.joinToString(" ")}): ${e.message}")
                lastOutput = "Exception: ${e.message}"
            }
        }

        // 所有方案都失敗才回傳 false
        return@withContext Pair(false, lastOutput)
    }
}
