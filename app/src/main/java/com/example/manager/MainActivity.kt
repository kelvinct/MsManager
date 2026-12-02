package com.example.manager

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState // 20261202
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.manager.models.AccountModel
import com.example.manager.utils.LinuxCommander
import com.example.manager.utils.R2Logger
import com.example.manager.utils.R2Storage
import com.example.manager.utils.RoomLock
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.*
import kotlin.coroutines.resume

data class DeviceSelection(
    val deviceId: String = "",
    val deviceName: String = "",
    val selectedAccount: String = "",
    val gameId: String = "",
    val selectedTime: Long = 0L
)

class MainActivity : ComponentActivity() {

    private var isProcessing = false
    var lastOperationLog by mutableStateOf("暂无日志")
    var transferProgress by mutableStateOf("")
    var isKeepScreenOn by mutableStateOf(false) // 20261130: 全局螢幕常亮狀態

    private lateinit var auth: FirebaseAuth
    private lateinit var db: FirebaseFirestore
    private var cloudListener: ListenerRegistration? = null
    private var devicesListener: ListenerRegistration? = null
    private var lockListener: ListenerRegistration? = null

    var cloudState by mutableStateOf<Map<String, AccountModel>>(emptyMap())
    var allDeviceSelections by mutableStateOf<List<DeviceSelection>>(emptyList())
    var currentLocks by mutableStateOf<Map<String, RoomLock.LockInfo>>(emptyMap())

    lateinit var myDeviceId: String
    lateinit var myDeviceName: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        checkStoragePermission()

        R2Storage.init(this)

        val prefs = getSharedPreferences("MS_PREFS", MODE_PRIVATE)
        myDeviceId = prefs.getString("DEVICE_ID", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("DEVICE_ID", it).apply()
        }
        myDeviceName = prefs.getString("DEVICE_NAME", null) ?: Build.MODEL.also {
            prefs.edit().putString("DEVICE_NAME", it).apply()
        }

        // 載入本地鎖快取
        currentLocks = RoomLock.loadLocalCache(this)

        auth = FirebaseAuth.getInstance()
        db = FirebaseFirestore.getInstance()

        if (auth.currentUser == null) {
            auth.signInAnonymously().addOnCompleteListener { task ->
                if (task.isSuccessful) {
                    Log.d("Firebase", "匿名登录成功: ${auth.currentUser?.uid}")
                    R2Logger.log("Firebase", "匿名登录成功")
                } else {
                    Log.e("Firebase", "匿名登录失败", task.exception)
                    R2Logger.error("Firebase", "匿名登录失败", task.exception)
                }
            }
        }
        // 20261130: 啟動時讀取並恢復上次的螢幕常亮設定
        isKeepScreenOn = prefs.getBoolean("KEEP_SCREEN_ON", false)
        if (isKeepScreenOn) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        setContent { MaterialTheme { FileManagerScreen() } }
    }
    // 20261130: 一鍵切換全局系統常亮（純原生免 Root 實作，支援所有 Android 手機）
    fun toggleGlobalKeepScreenOn() {
        // 1. 檢查是否已獲得「修改系統設定 (WRITE_SETTINGS)」標準權限
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.System.canWrite(this)) {
            Toast.makeText(this, "請先開啟「允許修改系統設定」權限", Toast.LENGTH_LONG).show()
            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
            return
        }

        // 2. 已獲授權，直接透過 Android 原生 API 修改全局息屏時間（完全不需要 su / Root）
        val targetState = !isKeepScreenOn
        try {
            val timeoutInt = if (targetState) 2147483647 else 120000
            val ok = Settings.System.putInt(contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, timeoutInt)

            if (ok) {
                isKeepScreenOn = targetState
                getSharedPreferences("MS_PREFS", MODE_PRIVATE).edit()
                    .putBoolean("KEEP_SCREEN_ON", targetState).apply()

                if (targetState) {
                    window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    Toast.makeText(this@MainActivity, "☀️ 已開啟全局螢幕常亮（遊戲掛機不熄屏）", Toast.LENGTH_SHORT).show()
                } else {
                    window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    Toast.makeText(this@MainActivity, "🌙 已關閉常亮（恢復 2 分鐘自動休眠）", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(this@MainActivity, "❌ 系統拒絕修改息屏時間", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this@MainActivity, "❌ 設定異常: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }


    private fun checkStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }
        } else {
            val permissions = arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            if (permissions.any { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }) {
                ActivityCompat.requestPermissions(this, permissions, 100)
            }
        }
    }

    private fun intToBytes(value: Int): ByteArray = byteArrayOf((value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte())
    private fun bytesToInt(b: ByteArray): Int = if (b.size < 4) 0 else (b[0].toInt() shl 24) or ((b[1].toInt() and 0xff) shl 16) or ((b[2].toInt() and 0xff) shl 8) or (b[3].toInt() and 0xff)

    // 20261130: 新增/更新備份（使用公共目錄中轉、不強制關閉遊戲、加上進度與完成提示）
    fun saveMergedAccount(name: String?, existingFullName: String?, isTW: Boolean, onComplete: (Boolean) -> Unit) {
        // if (isProcessing) return
        if (isProcessing) { Toast.makeText(this, "正在处理，请勿重复点击", Toast.LENGTH_SHORT).show(); return } // 20261130
        isProcessing = true

        val isUpdate = existingFullName != null // 20261130
        val srcDir = Constant.getSourcePath(isTW)
        val root = Constant.getBackupPath(isTW)
        val pkg = if (isTW) "jp.co.mixi.monsterstrikeTW" else "jp.co.mixi.monsterstrike"
        val model = if (existingFullName != null) AccountModel.fromFullName(existingFullName)
        else AccountModel().apply { setName(name ?: "New"); setCreateDate(System.currentTimeMillis()) }
        val targetFile = File(root, model.toFullName())

        // val cache10 = File(cacheDir, "c10_${System.currentTimeMillis()}")
        // val cache13 = File(cacheDir, "c13_${System.currentTimeMillis()}")
        // 20261130: 改用公共目錄作為中轉站，避免三星 Knox SELinux 攔截跨目錄讀寫
        val tempDir = File("/sdcard/Download/ms_temp").apply { mkdirs() }
        val cache10 = File(tempDir, "c10_${System.currentTimeMillis()}")
        val cache13 = File(tempDir, "c13_${System.currentTimeMillis()}")

        lifecycleScope.launch(Dispatchers.IO) {
            var success = false
            val logMsg = StringBuilder()
            try {
                // 20261130: 顯示頂部更新/新增進度橫幅
                withContext(Dispatchers.Main) {
                    transferProgress = if (isUpdate) "正在更新存檔: ${model.getName()} ..." else "正在新增備份: ${model.getName()} ..."
                }

                File(root).mkdirs()

                // val has13 = if (cache13.exists()) "cp \"$srcDir/${Constant.DATA13}\" \"${cache13.absolutePath}\"" else "true"
                // val cmd = "am force-stop $pkg ; sleep 1.5 ; " +
                //         "if [ -f \"$srcDir/${Constant.DATA10}\" ]; then cp \"$srcDir/${Constant.DATA10}\" \"${cache10.absolutePath}\" ; else exit 2 ; fi ; " +
                //         "if [ -f \"$srcDir/${Constant.DATA13}\" ]; then cp \"$srcDir/${Constant.DATA13}\" \"${cache13.absolutePath}\" ; fi ; " +
                //         "echo \"BACKUP_DONE\""

                // 20261130: 移除 am force-stop，更新與備份時不關閉正在運行的遊戲，並注入 SELinux 放行策略
                val path10 = cache10.absolutePath
                val path13 = cache13.absolutePath
                val dst10 = "$srcDir/${Constant.DATA10}"
                val dst13 = "$srcDir/${Constant.DATA13}"

                val cmd = """
                    CUR_CTX=`id -Z`
                    DOMAIN=`echo "${'$'}CUR_CTX" | cut -d: -f3`
                    if [ -x "/data/adb/ksud" ]; then
                        /data/adb/ksud sepolicy patch "permissive ${'$'}DOMAIN" >/dev/null 2>&1
                        /data/adb/ksud sepolicy patch "allow ${'$'}DOMAIN app_data_file dir *" >/dev/null 2>&1
                        /data/adb/ksud sepolicy patch "allow ${'$'}DOMAIN app_data_file file *" >/dev/null 2>&1
                    fi
                    if [ -f "$dst10" ]; then
                        cp -f "$dst10" "$path10" || exit 2
                        chmod 666 "$path10"
                    else
                        echo "ERROR: 找不到 ${Constant.DATA10}"
                        exit 3
                    fi
                    if [ -f "$dst13" ]; then
                        cp -f "$dst13" "$path13" || exit 4
                        chmod 666 "$path13"
                    fi
                    echo "BACKUP_DONE"
                """.trimIndent()

                val (cmdSuccess, cmdLog) = LinuxCommander.executeWithResult(cmd)
                logMsg.append("执行命令:\n$cmd\n\n日志:\n$cmdLog")
                // if (!cmdSuccess) return@launch
                if (!cmdSuccess || !cmdLog.contains("BACKUP_DONE")) return@launch // 20261130

                if (cache10.exists()) {
                    FileOutputStream(targetFile).use { out ->
                        val b10 = cache10.readBytes()
                        out.write(intToBytes(b10.size)); out.write(b10)
                        val b13 = if (cache13.exists()) cache13.readBytes() else byteArrayOf()
                        out.write(intToBytes(b13.size)); out.write(b13)
                    }
                    success = true

                    // 20261130: 記錄為當前活躍帳號
                    getSharedPreferences("MS_PREFS", MODE_PRIVATE).edit()
                        .putString("LAST_${if (isTW) "TW" else "JP"}", model.getName()).apply()

                    val roomCode = getSharedPreferences("MS_PREFS", MODE_PRIVATE).getString("ROOM_CODE", "") ?: ""
                    if (roomCode.isNotEmpty()) {
                        // 20261130: 顯示雲端同步提示
                        withContext(Dispatchers.Main) {
                            transferProgress = "本地已保存，正在同步至雲端: ${model.getName()} ..."
                        }
                        val gameId = if (isTW) "monst_tw" else "monst_jp"
                        uploadFullAccountToCloud(roomCode, model, gameId, targetFile) { }
                    }
                } else { logMsg.append("\n缓存文件不存在，游戏可能未运行过。") }
            } catch (e: Exception) { logMsg.append("\n异常: ${e.message}")
            } finally {
                if (cache10.exists()) cache10.delete()
                if (cache13.exists()) cache13.delete()
                isProcessing = false
                withContext(Dispatchers.Main) {
                    transferProgress = "" // 20261130
                    lastOperationLog = logMsg.toString()
                    // if (!success) AlertDialog.Builder(this@MainActivity).setTitle("备份失败").setMessage(logMsg.toString()).setPositiveButton("确定", null).show()
                    // 20261130: 更新/新增完成時彈出明確結果提示
                    if (success) {
                        val actionText = if (isUpdate) "更新" else "新增"
                        Toast.makeText(this@MainActivity, "✅ 帳號「${model.getName()}」${actionText}完成！", Toast.LENGTH_LONG).show()
                    } else {
                        AlertDialog.Builder(this@MainActivity).setTitle("备份失败").setMessage(logMsg.toString()).setPositiveButton("确定", null).show()
                    }
                    onComplete(success)
                }
            }
        }
    }

    // 20261130: 切換/恢復帳號（公共目錄中轉、SELinux 放行、修復權限、加上進度與完成提示）
    fun switchMergedAccount(fullName: String, isTW: Boolean, onComplete: (Boolean) -> Unit) {
        if (isProcessing) { Toast.makeText(this, "正在处理，请勿重复点击", Toast.LENGTH_SHORT).show(); return }
        isProcessing = true

        val root = Constant.getBackupPath(isTW)
        val srcDir = Constant.getSourcePath(isTW)
        val pkg = if (isTW) "jp.co.mixi.monsterstrikeTW" else "jp.co.mixi.monsterstrike"
        val backupFile = File(root, fullName)
        // val cache10 = File(cacheDir, "r10_${System.currentTimeMillis()}")
        // val cache13 = File(cacheDir, "r13_${System.currentTimeMillis()}")

        // 20261130: 改用公共目錄作為中轉站，避免 Root 跨 App 讀取本程式私有 cacheDir 被三星 SELinux 攔截
        val tempDir = File("/sdcard/Download/ms_temp").apply { mkdirs() }
        val cache10 = File(tempDir, "r10_${System.currentTimeMillis()}")
        val cache13 = File(tempDir, "r13_${System.currentTimeMillis()}")

        lifecycleScope.launch(Dispatchers.IO) {
            var success = false
            val logMsg = StringBuilder()
            val targetAccName = AccountModel.fromFullName(fullName).getName() // 20261130
            try {
                // 20261130: 顯示頂部切換進度橫幅
                withContext(Dispatchers.Main) {
                    transferProgress = "正在切換至帳號: $targetAccName ..."
                }

                if (!backupFile.exists()) {
                    val roomCode = getSharedPreferences("MS_PREFS", MODE_PRIVATE).getString("ROOM_CODE", "") ?: ""
                    if (roomCode.isEmpty()) {
                        logMsg.append("备份文件不存在，且未设置房间号，无法从云端下载")
                        return@launch
                    }
                    val gameId = if (isTW) "monst_tw" else "monst_jp"
                    val model = AccountModel.fromFullName(fullName)
                    withContext(Dispatchers.Main) { transferProgress = "正在从云端下载 ${model.getName()} ..." }
                    val downloaded = downloadFileFromStorage(roomCode, gameId, model.getName(), backupFile)
                    withContext(Dispatchers.Main) { transferProgress = "" }
                    if (!downloaded) {
                        logMsg.append("从云端下载失败，请查看☁️日志")
                        return@launch
                    }
                    logMsg.append("已从云端下载成功\n")
                    withContext(Dispatchers.Main) { transferProgress = "正在寫入存檔: $targetAccName ..." } // 20261130
                }

                FileInputStream(backupFile).use { inp ->
                    val head = ByteArray(4); if (inp.read(head) != 4) throw IOException("文件头读取失败")
                    val len10 = bytesToInt(head)
                    if (len10 in 1 until backupFile.length().toInt()) {
                        val b10 = ByteArray(len10); var read = 0
                        while (read < len10) { read += inp.read(b10, read, len10 - read) }
                        cache10.writeBytes(b10)
                        val head2 = ByteArray(4)
                        if (inp.read(head2) == 4) {
                            val len13 = bytesToInt(head2)
                            if (len13 > 0) {
                                val b13 = ByteArray(len13); read = 0
                                while (read < len13) { read += inp.read(b13, read, len13 - read) }
                                cache13.writeBytes(b13)
                            }
                        }
                    } else { cache10.writeBytes(backupFile.readBytes()) }
                }

                // val has13 = if (cache13.exists()) "cp ${cache13.absolutePath} $srcDir/${Constant.DATA13}" else "true"
                // val cmd = "am force-stop $pkg\n" +
                //         "sleep 1.5\n" +
                //         "cp ${cache10.absolutePath} $srcDir/${Constant.DATA10}\n" +
                //         "$has13\n" +
                //         "APP_UID=\$(stat -c %u /data/data/$pkg)\n" +
                //         "APP_GID=\$(stat -c %g /data/data/$pkg)\n" +
                //         "chown \$APP_UID:\$APP_GID $srcDir/${Constant.DATA10}\n" +
                //         "chmod 600 $srcDir/${Constant.DATA10}\n" +
                //         "restorecon $srcDir/${Constant.DATA10}\n" +
                //         "chown \$APP_UID:\$APP_GID $srcDir/${Constant.DATA13}\n" +
                //         "chmod 600 $srcDir/${Constant.DATA13}\n" +
                //         "restorecon $srcDir/${Constant.DATA13}\n" +
                //         "echo \"RESTORE_DONE\""

                // 20261130: 使用 ksud 放行 SELinux 策略，相容三星臨時 Root 與 Magisk，並完整修復目錄與檔案權限
                val path10 = cache10.absolutePath
                val path13 = cache13.absolutePath
                val dst10 = "$srcDir/${Constant.DATA10}"
                val dst13 = "$srcDir/${Constant.DATA13}"

                val cmd = """
                    CUR_CTX=`id -Z`
                    DOMAIN=`echo "${'$'}CUR_CTX" | cut -d: -f3`
                    if [ -x "/data/adb/ksud" ]; then
                        /data/adb/ksud sepolicy patch "permissive ${'$'}DOMAIN" >/dev/null 2>&1
                        /data/adb/ksud sepolicy patch "allow ${'$'}DOMAIN app_data_file dir *" >/dev/null 2>&1
                        /data/adb/ksud sepolicy patch "allow ${'$'}DOMAIN app_data_file file *" >/dev/null 2>&1
                    fi
                    am force-stop "$pkg"
                    sleep 1
                    if [ ! -d "$srcDir" ]; then
                        mkdir -p "$srcDir"
                    fi
                    APP_UID=`stat -c %u "/data/data/$pkg" 2>/dev/null`
                    APP_GID=`stat -c %g "/data/data/$pkg" 2>/dev/null`
                    if [ -z "${'$'}APP_UID" ] || [ "${'$'}APP_UID" = "0" ]; then
                        APP_UID=`dumpsys package "$pkg" | grep -m 1 "userId=" | sed 's/.*userId=\([0-9]*\).*/\1/'`
                        APP_GID="${'$'}APP_UID"
                    fi
                    if [ -z "${'$'}APP_UID" ] || [ "${'$'}APP_UID" = "0" ]; then
                        echo "ERROR: 无法获取UID"
                        exit 2
                    fi
                    rm -f "$dst10"
                    cp -f "$path10" "$dst10" || exit 3
                    if [ -f "$path13" ]; then
                        rm -f "$dst13"
                        cp -f "$path13" "$dst13" || exit 4
                    fi
                    chown "${'$'}APP_UID:${'$'}APP_GID" "$srcDir"
                    chmod 771 "$srcDir"
                    chown "${'$'}APP_UID:${'$'}APP_GID" "$dst10" || exit 5
                    chmod 600 "$dst10" || exit 6
                    restorecon "$dst10"
                    if [ -f "$dst13" ]; then
                        chown "${'$'}APP_UID:${'$'}APP_GID" "$dst13" || exit 7
                        chmod 600 "$dst13" || exit 8
                        restorecon "$dst13"
                    fi
                    echo "RESTORE_DONE"
                """.trimIndent()

                logMsg.append("执行命令:\n$cmd\n\n日志:\n")
                val (cmdSuccess, cmdLog) = LinuxCommander.executeWithResult(cmd)
                logMsg.append(cmdLog)

                if (cmdSuccess && cmdLog.contains("RESTORE_DONE")) {
                    val m = AccountModel.fromFullName(fullName).apply {
                        setFrequency(getFrequency() + 1)
                        setLastUsedTime(System.currentTimeMillis())
                    }
                    val newFile = File(root, m.toFullName())

                    // ★ 安全重命名：先刪目標，失敗時用 copy+delete
                    if (backupFile.absolutePath != newFile.absolutePath) {
                        if (newFile.exists()) {
                            Log.w("MS_SWITCH", "目標檔案已存在，先刪除: ${newFile.name}")
                            newFile.delete()
                        }
                        val renamed = backupFile.renameTo(newFile)
                        if (!renamed) {
                            Log.w("MS_SWITCH", "renameTo 失敗，改用 copy+delete")
                            try {
                                backupFile.copyTo(newFile, overwrite = true)
                                backupFile.delete()
                            } catch (e: Exception) {
                                Log.e("MS_SWITCH", "copy+delete 失敗", e)
                            }
                        }
                        getSharedPreferences("MS_PREFS", MODE_PRIVATE).edit()
                            .putString("LAST_${if (isTW) "TW" else "JP"}", m.getName()).apply()
                    }
                    success = true

                    val roomCode = getSharedPreferences("MS_PREFS", MODE_PRIVATE).getString("ROOM_CODE", "") ?: ""
                    val gameId = if (isTW) "monst_tw" else "monst_jp"
                    if (roomCode.isNotEmpty()) {
                        uploadFullAccountToCloud(roomCode, m, gameId, newFile) { }
                        updateMySelection(roomCode, gameId, m.getName())
                    }
                }
            } catch (e: Exception) { logMsg.append("\n异常: ${e.message}")
            } finally {
                if (cache10.exists()) cache10.delete()
                if (cache13.exists()) cache13.delete()
                isProcessing = false
                withContext(Dispatchers.Main) {
                    transferProgress = "" // 20261130
                    lastOperationLog = logMsg.toString()
                    // if (!success) AlertDialog.Builder(this@MainActivity).setTitle("恢复失败").setMessage(logMsg.toString()).setPositiveButton("确定", null).show()
                    // 20261130: 切換完成時彈出明確提示
                    if (success) {
                        Toast.makeText(
                            this@MainActivity,
                            "✅ 已切換至帳號「$targetAccName」",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        AlertDialog.Builder(this@MainActivity).setTitle("恢复失败")
                            .setMessage(logMsg.toString()).setPositiveButton("确定", null).show()
                    }

                    onComplete(success)
                }
            }
        }
    }


                    // ★★★ 嘗試上鎖後切換（每帳號獨立鎖 + 異步 unlock）★★★
    fun tryLockAndSwitch(fullName: String, isTW: Boolean, onResult: (Boolean, String) -> Unit) {
        val roomCode = getSharedPreferences("MS_PREFS", MODE_PRIVATE).getString("ROOM_CODE", "") ?: ""
        if (roomCode.isEmpty()) {
            switchMergedAccount(fullName, isTW) { onResult(it, "") }
            return
        }

        val model = AccountModel.fromFullName(fullName)
        val gameId = if (isTW) "monst_tw" else "monst_jp"

        lifecycleScope.launch(Dispatchers.IO) {
            val errorMsg = RoomLock.tryLock(db, roomCode, myDeviceId, myDeviceName, model.getName(), gameId)

            withContext(Dispatchers.Main) {
                if (errorMsg == null) {
                    switchMergedAccount(fullName, isTW) { success ->
                        lifecycleScope.launch(Dispatchers.IO) {
                            RoomLock.unlock(db, roomCode, myDeviceId, model.getName(), gameId)
                        }
                        onResult(success, "")
                    }
                } else {
                    val parts = errorMsg.split("|")
                    val errorType = parts.getOrNull(0) ?: "UNKNOWN"
                    val userMsg = when (errorType) {
                        "LOCKED_BY" -> {
                            val holderName = parts.getOrNull(1) ?: "其他設備"
                            val accName = parts.getOrNull(2) ?: ""
                            "🔒 $holderName 正在使用「$accName」，請選其他帳號"
                        }
                        "COOLDOWN" -> {
                            val remaining = parts.getOrNull(1) ?: "30"
                            "⏱️ 冷卻中，請等 $remaining 秒後再試"
                        }
                        else -> "❌ 無法切換：$errorMsg"
                    }
                    onResult(false, userMsg)
                }
            }
        }
    }

    fun renameAccount(oldFullName: String, newName: String, isTW: Boolean, onComplete: () -> Unit) {
        val root = File(Constant.getBackupPath(isTW))
        val oldFile = File(root, oldFullName)
        val oldModel = AccountModel.fromFullName(oldFullName)
        val model = AccountModel.fromFullName(oldFullName).apply { setName(newName) }
        val newFile = File(root, model.toFullName())
        if (oldFile.exists() && oldFile.renameTo(newFile)) {
            val key = "LAST_${if(isTW) "TW" else "JP"}"
            val prefs = getSharedPreferences("MS_PREFS", MODE_PRIVATE)
            if (prefs.getString(key, "") == oldModel.getName()) prefs.edit().putString(key, newName).apply()
            onComplete()
        }
    }

    fun deleteAccount(fullName: String, isTW: Boolean, onComplete: () -> Unit) {
        File(Constant.getBackupPath(isTW), fullName).delete(); onComplete()
    }

    fun resetAllColors(isTW: Boolean, onComplete: () -> Unit) {
        lifecycleScope.launch(Dispatchers.IO) {
            val root = File(Constant.getBackupPath(isTW))
            if (root.exists()) {
                root.listFiles()?.forEach { file ->
                    val model = AccountModel.fromFullName(file.name)
                    if (model.getLastUsedTime() != 0L) {
                        val newModel = AccountModel().apply {
                            setName(model.getName())
                            setFrequency(model.getFrequency())
                            setCreateDate(model.getCreateDate())
                            setLastUsedTime(0L)
                        }
                        val newFile = File(root, newModel.toFullName())
                        file.renameTo(newFile)

                        val roomCode = getSharedPreferences("MS_PREFS", MODE_PRIVATE).getString("ROOM_CODE", "") ?: ""
                        if (roomCode.isNotEmpty()) {
                            val gameId = if (isTW) "monst_tw" else "monst_jp"
                            uploadFullAccountToCloud(roomCode, newModel, gameId, newFile) { }
                        }
                    }
                }
            }
            getSharedPreferences("MS_PREFS", MODE_PRIVATE).edit()
                .remove("LAST_${if(isTW) "TW" else "JP"}").apply()
            withContext(Dispatchers.Main) { onComplete() }
        }
    }

    fun clearMyDeviceFromCloud(onComplete: (Boolean) -> Unit) {
        val roomCode = getSharedPreferences("MS_PREFS", MODE_PRIVATE).getString("ROOM_CODE", "") ?: ""
        if (roomCode.isEmpty()) {
            Toast.makeText(this, "请先设置房间号", Toast.LENGTH_SHORT).show()
            onComplete(false)
            return
        }
        db.collection("rooms").document(roomCode)
            .collection("devices").document(myDeviceId)
            .delete()
            .addOnSuccessListener {
                R2Logger.log("Settings", "已从云端移除本机设备记录: $myDeviceName")
                onComplete(true)
            }
            .addOnFailureListener { e ->
                R2Logger.error("Settings", "移除设备记录失败", e)
                onComplete(false)
            }
    }

    fun clearLocalBackups(onComplete: (Int) -> Unit) {
        lifecycleScope.launch(Dispatchers.IO) {
            var deleteCount = 0
            val paths = listOf(
                Constant.getBackupPath(true),
                Constant.getBackupPath(false)
            )
            for (path in paths) {
                val dir = File(path)
                if (dir.exists()) {
                    dir.listFiles()?.forEach { file ->
                        if (file.isFile && file.delete()) {
                            deleteCount++
                        }
                    }
                }
            }
            withContext(Dispatchers.Main) {
                R2Logger.log("Settings", "清理本地备份: 删除了 $deleteCount 个文件")
                onComplete(deleteCount)
            }
        }
    }

    // ==================== R2 文件上傳/下載 ====================

    private suspend fun uploadFileToStorage(roomCode: String, gameId: String, accountName: String, localFile: File): Boolean {
        val key = "rooms/$roomCode/files/${gameId}_${accountName}.bin"
        return R2Storage.uploadFile(localFile, key)
    }

    private suspend fun downloadFileFromStorage(roomCode: String, gameId: String, accountName: String, targetFile: File): Boolean {
        val key = "rooms/$roomCode/files/${gameId}_${accountName}.bin"
        return R2Storage.downloadFile(key, targetFile)
    }

    fun uploadFullAccountToCloud(roomCode: String, account: AccountModel, gameId: String, localFile: File, onResult: (Boolean) -> Unit) {
        if (roomCode.isEmpty()) { onResult(false); return }

        account.gameId = gameId
        account.isCloudSynced = true
        val docId = "${gameId}_${account.getName()}"
        account.cloudId = docId

        lifecycleScope.launch(Dispatchers.IO) {
            val metaOk = suspendCancellableCoroutine<Boolean> { cont ->
                db.collection("rooms").document(roomCode)
                    .collection("accounts").document(docId)
                    .set(account)
                    .addOnSuccessListener { cont.resume(true) }
                    .addOnFailureListener { cont.resume(false) }
            }

            val fileOk = uploadFileToStorage(roomCode, gameId, account.getName(), localFile)

            withContext(Dispatchers.Main) {
                lastOperationLog = if (metaOk && fileOk) "已上传到云端: ${account.getName()}"
                else "上传失败: 元数据=$metaOk, 文件=$fileOk"
                onResult(metaOk && fileOk)
            }
        }
    }

    fun uploadAllToCloud(isTW: Boolean, onComplete: (Int, Int) -> Unit) {
        val roomCode = getSharedPreferences("MS_PREFS", MODE_PRIVATE).getString("ROOM_CODE", "") ?: ""
        if (roomCode.isEmpty()) {
            Toast.makeText(this, "请先设置房间号", Toast.LENGTH_SHORT).show()
            onComplete(0, 0)
            return
        }

        val root = File(Constant.getBackupPath(isTW))
        if (!root.exists()) {
            Toast.makeText(this, "本地没有备份文件", Toast.LENGTH_SHORT).show()
            onComplete(0, 0)
            return
        }

        val gameId = if (isTW) "monst_tw" else "monst_jp"
        val files = root.listFiles()?.filter { it.isFile } ?: emptyList()
        if (files.isEmpty()) {
            Toast.makeText(this, "本地没有备份文件", Toast.LENGTH_SHORT).show()
            onComplete(0, 0)
            return
        }

        R2Logger.log("Batch", "开始批量上传 ${files.size} 个文件到 R2")

        lifecycleScope.launch(Dispatchers.IO) {
            var successCount = 0
            var failCount = 0

            for ((index, file) in files.withIndex()) {
                try {
                    val model = AccountModel.fromFullName(file.name)
                    val docId = "${gameId}_${model.getName()}"
                    model.gameId = gameId
                    model.isCloudSynced = true
                    model.cloudId = docId

                    withContext(Dispatchers.Main) {
                        transferProgress = "正在上传 ${index + 1}/${files.size}: ${model.getName()}"
                    }

                    R2Logger.log("Batch", "--- 第 ${index + 1}/${files.size} 个: ${model.getName()} ---")

                    val metaOk = suspendCancellableCoroutine<Boolean> { cont ->
                        db.collection("rooms").document(roomCode)
                            .collection("accounts").document(docId)
                            .set(model)
                            .addOnSuccessListener { cont.resume(true) }
                            .addOnFailureListener { cont.resume(false) }
                    }

                    val fileOk = uploadFileToStorage(roomCode, gameId, model.getName(), file)

                    if (metaOk && fileOk) successCount++ else failCount++
                } catch (e: Exception) {
                    R2Logger.error("Batch", "批量上传失败: ${file.name}", e)
                    failCount++
                }
            }

            withContext(Dispatchers.Main) {
                transferProgress = ""
                lastOperationLog = "批量上传完成: 成功 $successCount 个，失败 $failCount 个"
                R2Logger.log("Batch", "批量上传结束: 成功=$successCount, 失败=$failCount")
                onComplete(successCount, failCount)
            }
        }
    }

    fun restoreAllFromCloud(isTW: Boolean, onProgress: (Int, Int, String) -> Unit, onComplete: (Int, Int, Int) -> Unit) {
        val roomCode = getSharedPreferences("MS_PREFS", MODE_PRIVATE).getString("ROOM_CODE", "") ?: ""
        if (roomCode.isEmpty()) {
            Toast.makeText(this, "请先设置房间号", Toast.LENGTH_SHORT).show()
            onComplete(0, 0, 0)
            return
        }

        val gameId = if (isTW) "monst_tw" else "monst_jp"
        val root = File(Constant.getBackupPath(isTW))
        if (!root.exists()) root.mkdirs()

        lifecycleScope.launch(Dispatchers.IO) {
            var successCount = 0
            var failCount = 0
            var skipCount = 0

            try {
                withContext(Dispatchers.Main) { transferProgress = "正在获取云端账号列表..." }

                val snapshot = suspendCancellableCoroutine<com.google.firebase.firestore.QuerySnapshot> { cont ->
                    db.collection("rooms").document(roomCode)
                        .collection("accounts")
                        .whereEqualTo("gameId", gameId)
                        .get()
                        .addOnSuccessListener { cont.resume(it) }
                        .addOnFailureListener { e -> cont.cancel(e) }
                }

                val cloudAccounts = snapshot.toObjects(AccountModel::class.java)
                R2Logger.log("Restore", "云端共有 ${cloudAccounts.size} 个账号")

                if (cloudAccounts.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        transferProgress = ""
                        onComplete(0, 0, 0)
                    }
                    return@launch
                }

                for ((index, account) in cloudAccounts.withIndex()) {
                    try {
                        withContext(Dispatchers.Main) {
                            onProgress(index + 1, cloudAccounts.size, account.getName())
                        }

                        val localFile = File(root, account.toFullName())
                        if (localFile.exists()) {
                            skipCount++
                            successCount++
                            continue
                        }

                        val downloaded = downloadFileFromStorage(roomCode, gameId, account.getName(), localFile)
                        if (downloaded) successCount++ else failCount++
                    } catch (e: Exception) {
                        R2Logger.error("Restore", "处理账号失败: ${account.getName()}", e)
                        failCount++
                    }
                }

                withContext(Dispatchers.Main) {
                    transferProgress = ""
                    lastOperationLog = "从云端恢复完成:\n成功: $successCount (跳过 $skipCount)\n失败: $failCount"
                    onComplete(successCount, failCount, skipCount)
                }
            } catch (e: Exception) {
                R2Logger.error("Restore", "从云端恢复失败", e)
                withContext(Dispatchers.Main) {
                    transferProgress = ""
                    lastOperationLog = "从云端恢复失败: ${e.message}"
                    onComplete(0, 0, 0)
                }
            }
        }
    }

    // ==================== 雲端同步 ====================

    fun listenToCloud(roomCode: String, gameId: String, onCloudData: (List<AccountModel>) -> Unit) {
        if (roomCode.isEmpty()) return
        cloudListener?.remove()

        cloudListener = db.collection("rooms").document(roomCode)
            .collection("accounts")
            .whereEqualTo("gameId", gameId)
            .addSnapshotListener { snapshot, e ->
                if (e != null) { Log.e("Firebase", "监听账号失败", e); return@addSnapshotListener }
                val cloudAccounts = snapshot?.toObjects(AccountModel::class.java) ?: emptyList()
                cloudState = cloudAccounts.associateBy { it.getName() }
                onCloudData(cloudAccounts)
            }
    }

    fun listenToDevices(roomCode: String, gameId: String) {
        if (roomCode.isEmpty()) return
        devicesListener?.remove()

        devicesListener = db.collection("rooms").document(roomCode)
            .collection("devices")
            .addSnapshotListener { snapshot, e ->
                if (e != null) { Log.e("Firebase", "监听设备失败", e); return@addSnapshotListener }
                val devices = snapshot?.toObjects(DeviceSelection::class.java) ?: emptyList()
                allDeviceSelections = devices.filter { it.gameId == gameId }
            }
    }

    fun listenToLocks(roomCode: String, gameId: String) {
        if (roomCode.isEmpty()) return
        lockListener?.remove()
        lockListener = RoomLock.listenLocks(db, roomCode, gameId) { locks ->
            currentLocks = locks
            RoomLock.saveLocalCache(this, locks)
        }
    }

    fun updateMySelection(roomCode: String, gameId: String, accountName: String) {
        if (roomCode.isEmpty()) return
        val data = DeviceSelection(
            deviceId = myDeviceId,
            deviceName = myDeviceName,
            selectedAccount = accountName,
            gameId = gameId,
            selectedTime = System.currentTimeMillis()
        )
        db.collection("rooms").document(roomCode)
            .collection("devices").document(myDeviceId)
            .set(data)
            .addOnSuccessListener { Log.d("Firebase", "本机选中已上传: $accountName") }
            .addOnFailureListener { e -> Log.e("Firebase", "本机选中上传失败", e) }
    }

    override fun onDestroy() {
        super.onDestroy()
        cloudListener?.remove()
        devicesListener?.remove()
        lockListener?.remove()
    }
}

// ==================== Compose UI ====================

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun FileManagerScreen() {
    val context = LocalContext.current as MainActivity
    val prefs = context.getSharedPreferences("MS_PREFS", Context.MODE_PRIVATE)
    var isTW by remember { mutableStateOf(prefs.getBoolean("SAVED_IS_TW", true)) }
    var isDeleteLocked by remember { mutableStateOf(true) }
    // ★ 防並發刷新
    var isRefreshing by remember { mutableStateOf(false) }

    var showAddDialog by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showAboutDialog by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var showLogDialog by remember { mutableStateOf(false) }
    var showR2LogDialog by remember { mutableStateOf(false) }
    var showResetConfirm by remember { mutableStateOf(false) }
    var showDevicesDialog by remember { mutableStateOf(false) }
    var showCleanOwnDialog by remember { mutableStateOf(false) }

    var showRoomDialog by remember { mutableStateOf(false) }
    var currentRoomCode by remember { mutableStateOf(prefs.getString("ROOM_CODE", "") ?: "") }
    var roomInput by remember { mutableStateOf(currentRoomCode) }

    var accountNameInput by remember { mutableStateOf("") }
    var renameInput by remember { mutableStateOf("") }
    var accountToRename by remember { mutableStateOf("") }
    var accountToDelete by remember { mutableStateOf("") }

    val backupList = remember { mutableStateListOf<String>() }
    val sdf = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    val listState = rememberLazyListState() // 20261202: 列表捲動狀態，用於一鍵定位最後使用帳號
    val coroutineScope = rememberCoroutineScope() // 20261202: 協程作用域，用於執行平滑捲動動畫
    var lastActiveName by remember(isTW) { mutableStateOf(prefs.getString("LAST_${if(isTW) "TW" else "JP"}", "") ?: "") }

    // ★★★ 去重版 refreshList ★★★
    fun refreshList() {
        if (isRefreshing) {
            Log.d("MS_REFRESH", "跳過並發刷新")
            return
        }
        isRefreshing = true
        try {
            val root = File(Constant.getBackupPath(isTW))
            if (!root.exists()) root.mkdirs()

            val rawList = root.list()?.toList() ?: emptyList()

            // 按「帳號名」去重（保留修改時間最新嘅）
            val seen = mutableSetOf<String>()
            val uniqueList = rawList
                .map { File(root, it) }
                .filter { it.isFile }
                .sortedByDescending { it.lastModified() }
                .filter { file ->
                    val name = AccountModel.fromFullName(file.name).getName()
                    seen.add(name)
                }
                .map { it.name }
                .sortedBy { it.lowercase() }

            backupList.clear()
            backupList.addAll(uniqueList)
            lastActiveName = prefs.getString("LAST_${if(isTW) "TW" else "JP"}", "") ?: ""

            // 自動清理重複檔
            if (uniqueList.size < rawList.size) {
                val keepNames = uniqueList.toSet()
                rawList.filter { it !in keepNames }.forEach { oldName ->
                    try {
                        File(root, oldName).delete()
                        Log.d("MS_DEDUP", "已刪除重複: $oldName")
                    } catch (e: Exception) {
                        Log.e("MS_DEDUP", "刪除失敗", e)
                    }
                }
            }
        } finally {
            isRefreshing = false
        }
    }

    LaunchedEffect(isTW, currentRoomCode) {
        prefs.edit().putBoolean("SAVED_IS_TW", isTW).apply()
        refreshList()

        if (currentRoomCode.isNotEmpty()) {
            val currentGameId = if (isTW) "monst_tw" else "monst_jp"
            context.listenToCloud(currentRoomCode, currentGameId) { cloudAccounts ->
                Log.d("Firebase", "云端数据更新: ${cloudAccounts.size} 个账号")
            }
            context.listenToDevices(currentRoomCode, currentGameId)
            context.listenToLocks(currentRoomCode, currentGameId)
        }
    }

    LaunchedEffect(lastActiveName, isTW, currentRoomCode) {
        if (currentRoomCode.isNotEmpty() && lastActiveName.isNotEmpty()) {
            val currentGameId = if (isTW) "monst_tw" else "monst_jp"
            context.updateMySelection(currentRoomCode, currentGameId, lastActiveName)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    // ★ 帶動畫效果嘅版本切換按鈕
                    val interactionSource = remember { MutableInteractionSource() }
                    val isPressed by interactionSource.collectIsPressedAsState()

                    val scale by animateFloatAsState(
                        targetValue = if (isPressed) 0.92f else 1f,
                        animationSpec = tween(durationMillis = 100),
                        label = "scale"
                    )

                    val targetColor = if (isTW) Color(0xFF1976D2) else Color(0xFFD32F2F)
                    val animatedColor by animateColorAsState(
                        targetValue = targetColor,
                        animationSpec = tween(durationMillis = 300),
                        label = "color"
                    )

                    val rotation by animateFloatAsState(
                        targetValue = if (isTW) 0f else 180f,
                        animationSpec = tween(durationMillis = 400),
                        label = "rotation"
                    )

                    Button(
                        onClick = { isTW = !isTW },
                        interactionSource = interactionSource,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = animatedColor,
                            contentColor = Color.White
                        ),
                        shape = MaterialTheme.shapes.medium,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier
                            .scale(scale)
                            .padding(4.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "⇄",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .rotate(rotation)
                                    .padding(end = 4.dp)
                            )
                            Text(
                                text = if (isTW) "台版" else "日版",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                },
                actions = {
                    // 📱 設備監控
                    IconButton(onClick = { showDevicesDialog = true }) {
                        BadgedBox(badge = {
                            if (context.allDeviceSelections.size > 1) {
                                Badge { Text("${context.allDeviceSelections.size}") }
                            }
                        }) { Icon(Icons.Default.Devices, "设备监控") }
                    }
                    // 🚪 房間號
                    IconButton(onClick = { roomInput = currentRoomCode; showRoomDialog = true }) {
                        Icon(Icons.Default.MeetingRoom, "房间号",
                            tint = if (currentRoomCode.isEmpty()) Color.Red else Color.Unspecified)
                    }
                    // 🔒 鎖定
                    IconButton(onClick = { isDeleteLocked = !isDeleteLocked }) {
                        Icon(if (isDeleteLocked) Icons.Default.Lock else Icons.Default.LockOpen, null)
                    }
                    // ⋮ 選單
                    IconButton(onClick = { showMenu = true }) { Icon(Icons.Default.MoreVert, null) }
                    DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                        // ☁️ R2 日誌
                        DropdownMenuItem(
                            text = {
                                Text(
                                    if (R2Logger.logs.isNotEmpty()) "☁️ R2 日誌 (${R2Logger.logs.size})"
                                    else "☁️ R2 日誌"
                                )
                            },
                            leadingIcon = {
                                Icon(Icons.Default.Cloud, null,
                                    tint = if (R2Logger.logs.isNotEmpty()) Color(0xFF2196F3) else Color.Unspecified)
                            },
                            onClick = { showR2LogDialog = true; showMenu = false }
                        )
                        // 🐞 操作日誌
                        DropdownMenuItem(
                            text = { Text("🐞 操作日誌") },
                            leadingIcon = { Icon(Icons.Default.BugReport, null) },
                            onClick = { showLogDialog = true; showMenu = false }
                        )
                        Divider()
                        // 批量上傳
                        DropdownMenuItem(
                            text = { Text("全部上传到云端（含文件）") },
                            leadingIcon = { Icon(Icons.Default.CloudUpload, null) },
                            onClick = {
                                showMenu = false
                                AlertDialog.Builder(context)
                                    .setTitle("批量上传")
                                    .setMessage("将上传 ${backupList.size} 个账号。\n\n⚠️ 每个约 28MB\n\n确定？")
                                    .setPositiveButton("开始") { _, _ ->
                                        context.uploadAllToCloud(isTW) { success, fail ->
                                            AlertDialog.Builder(context)
                                                .setTitle("批量上传完成")
                                                .setMessage("成功: $success 个\n失败: $fail 个")
                                                .setPositiveButton("确定", null)
                                                .show()
                                        }
                                    }
                                    .setNegativeButton("取消", null)
                                    .show()
                            }
                        )
                        // 從雲端恢復
                        DropdownMenuItem(
                            text = { Text("从云端恢复所有（新设备）") },
                            leadingIcon = { Icon(Icons.Default.CloudDownload, null) },
                            onClick = {
                                showMenu = false
                                AlertDialog.Builder(context)
                                    .setTitle("从云端恢复")
                                    .setMessage("将从 R2 下载所有账号文件。\n\n⚠️ 每个约 28MB\n\n已存在的会自动跳过。")
                                    .setPositiveButton("开始") { _, _ ->
                                        context.restoreAllFromCloud(isTW,
                                            onProgress = { current, total, name ->
                                                context.transferProgress = "正在下载 $current/$total: $name"
                                            },
                                            onComplete = { success, fail, skip ->
                                                AlertDialog.Builder(context)
                                                    .setTitle("从云端恢复完成")
                                                    .setMessage("成功: $success (跳过 $skip)\n失败: $fail")
                                                    .setPositiveButton("确定") { _, _ -> refreshList() }
                                                    .show()
                                            }
                                        )
                                    }
                                    .setNegativeButton("取消", null)
                                    .show()
                            }
                        )
                        Divider()
                        // 清理本機記錄
                        // 20261130: 全局螢幕常亮開關
                        DropdownMenuItem(
                            text = {
                                Text(if (context.isKeepScreenOn) "☀️ 螢幕常亮：已開啟" else "🌙 螢幕常亮：已關閉")
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = if (context.isKeepScreenOn) Icons.Default.BrightnessHigh else Icons.Default.BrightnessLow,
                                    contentDescription = null,
                                    tint = if (context.isKeepScreenOn) Color(0xFFFF9800) else Color.Unspecified
                                )
                            },
                            onClick = {
                                context.toggleGlobalKeepScreenOn()
                                showMenu = false
                            }
                        )

                        DropdownMenuItem(
                            text = { Text("清理本機記錄") },
                            leadingIcon = { Icon(Icons.Default.DeleteSweep, null) },
                            onClick = { showCleanOwnDialog = true; showMenu = false }
                        )
                        // 重置顏色
                        DropdownMenuItem(
                            text = { Text("重置所有顏色") },
                            leadingIcon = { Icon(Icons.Default.Refresh, null) },
                            onClick = { showResetConfirm = true; showMenu = false }
                        )
                        // 關於
                        DropdownMenuItem(
                            text = { Text("關於本程式") },
                            leadingIcon = { Icon(Icons.Default.Info, null) },
                            onClick = { showAboutDialog = true; showMenu = false }
                        )
                    }
                }
            )
        },
        /*
        floatingActionButton = {
            Column(horizontalAlignment = Alignment.End) {
                if (lastActiveName.isNotEmpty()) {
                    SmallFloatingActionButton(
                        onClick = { if (!isDeleteLocked) {
                            val f = backupList.find { AccountModel.fromFullName(it).getName() == lastActiveName }
                            f?.let { context.saveMergedAccount(null, it, isTW) { refreshList() } }
                        } else { Toast.makeText(context, "請先解鎖", Toast.LENGTH_SHORT).show() } },
                        containerColor = if (isDeleteLocked) Color.LightGray else MaterialTheme.colorScheme.secondaryContainer
                    ) { Icon(Icons.Default.Refresh, null, tint = if(isDeleteLocked) Color.Gray else Color.Unspecified) }
                }
                Spacer(Modifier.height(8.dp))
                FloatingActionButton(onClick = { accountNameInput = ""; showAddDialog = true }) { Icon(Icons.Default.Add, null) }
            }
        }*/
        floatingActionButton = {
            Column(horizontalAlignment = Alignment.End) {
                // 20261202: 一鍵定位按鈕永遠顯示（不受 lastActiveName 限制）
                SmallFloatingActionButton(
                    onClick = {
                        if (lastActiveName.isEmpty()) {
                            Toast.makeText(context, "尚未切換過任何帳號", Toast.LENGTH_SHORT).show()
                            return@SmallFloatingActionButton
                        }
                        val targetIndex = backupList.indexOfFirst {
                            AccountModel.fromFullName(it).getName() == lastActiveName
                        }
                        if (targetIndex >= 0) {
                            coroutineScope.launch {
                                listState.animateScrollToItem(targetIndex)
                            }
                        } else {
                            Toast.makeText(context, "找不到上次使用的帳號", Toast.LENGTH_SHORT).show()
                        }
                    },
                    containerColor = Color(0xFF2196F3),
                    contentColor = Color.White
                ) {
                    Icon(Icons.Default.MyLocation, contentDescription = "定位上次使用帳號")
                }
                Spacer(Modifier.height(8.dp))

                // 原有的更新備份小按鈕（有選中帳號時顯示）
                if (lastActiveName.isNotEmpty()) {
                    SmallFloatingActionButton(
                        onClick = { if (!isDeleteLocked) {
                            val f = backupList.find { AccountModel.fromFullName(it).getName() == lastActiveName }
                            f?.let { context.saveMergedAccount(null, it, isTW) { refreshList() } }
                        } else { Toast.makeText(context, "請先解鎖", Toast.LENGTH_SHORT).show() } },
                        containerColor = if (isDeleteLocked) Color.LightGray else MaterialTheme.colorScheme.secondaryContainer
                    ) { Icon(Icons.Default.Refresh, null, tint = if(isDeleteLocked) Color.Gray else Color.Unspecified) }
                    Spacer(Modifier.height(8.dp))
                }

                // 原有的新增備份主按鈕（永遠顯示）
                FloatingActionButton(onClick = { accountNameInput = ""; showAddDialog = true }) { Icon(Icons.Default.Add, null) }
            }
        }

    ) { padding ->
        Column(modifier = Modifier.padding(padding).fillMaxSize()) {
            if (context.transferProgress.isNotEmpty()) {
                Surface(color = Color(0xFFFFF3E0), modifier = Modifier.fillMaxWidth()) {
                    Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text(context.transferProgress, fontSize = 13.sp, color = Color(0xFFE65100))
                    }
                }
            }

            // LazyColumn(modifier = Modifier.fillMaxSize()) {
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) { // 20261202: 綁定 listState 支援一鍵定位

                items(backupList, key = { it }) { fullName ->
                    val localModel = AccountModel.fromFullName(fullName)
                    val cloudModel = context.cloudState[localModel.getName()]
                    val model = if (cloudModel != null && cloudModel.getLastUsedTime() > localModel.getLastUsedTime()) cloudModel else localModel

                    val lock = context.currentLocks[model.getName()]
                    val isLockedByOther = lock != null && lock.holderDeviceId != context.myDeviceId

                    val isLast = model.getName() == lastActiveName

                    // ★ 所有設備（包括自己）
                    val allDevicesUsingThis = context.allDeviceSelections.filter {
                        it.selectedAccount == model.getName()
                    }
                    val myDeviceSelection = allDevicesUsingThis.firstOrNull {
                        it.deviceId == context.myDeviceId
                    }
                    val otherDevicesUsingThis = allDevicesUsingThis.filter {
                        it.deviceId != context.myDeviceId
                    }

                    val existsInCloud = cloudModel != null
                    val isUsed = model.isUsedToday()

                    val cardColor = when {
                        isLockedByOther -> Color(0xFFBDBDBD)
                        isLast -> Color(0xFF2196F3)
                        isUsed -> Color(0xFFFFEE58)
                        else -> Color(0xFFA5D6A7)
                    }

                    val dismissState = rememberSwipeToDismissBoxState(confirmValueChange = {
                        if (it == SwipeToDismissBoxValue.EndToStart) {
                            if (isLockedByOther) {
                                Toast.makeText(context, "🔒 被鎖定中，無法刪除", Toast.LENGTH_SHORT).show(); false
                            } else if (isDeleteLocked) {
                                Toast.makeText(context, "鎖定中", Toast.LENGTH_SHORT).show(); false
                            } else {
                                accountToDelete = fullName; showDeleteConfirm = true; false
                            }
                        } else false
                    })

                    SwipeToDismissBox(state = dismissState, enableDismissFromStartToEnd = false, backgroundContent = {
                        Box(Modifier.fillMaxSize().padding(8.dp).background(
                            if (dismissState.targetValue == SwipeToDismissBoxValue.EndToStart) Color.Red else Color.Transparent,
                            MaterialTheme.shapes.medium), contentAlignment = Alignment.CenterEnd) {
                            Icon(Icons.Default.Delete, null, tint = Color.White, modifier = Modifier.padding(end = 16.dp))
                        }
                    }) {
                        Card(colors = CardDefaults.cardColors(containerColor = cardColor),
                            modifier = Modifier.fillMaxWidth().padding(8.dp).combinedClickable(
                                onClick = {
                                    if (isLockedByOther) {
                                        Toast.makeText(context, "🔒 ${lock!!.holderDeviceName} 正在使用此帳號", Toast.LENGTH_SHORT).show()
                                        return@combinedClickable
                                    }
                                    doSwitch(context, model, fullName, isTW, prefs, ::refreshList)
                                },
                                onLongClick = {
                                    if (isLockedByOther) return@combinedClickable
                                    accountToRename = fullName
                                    renameInput = model.getName()
                                    showRenameDialog = true
                                }
                            )) {
                            Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (isLast) Icon(Icons.AutoMirrored.Filled.ArrowForward, null, tint = Color.White, modifier = Modifier.padding(end = 8.dp))

                                Column(modifier = Modifier.weight(1f)) {
                                    // 帳號名
                                    Text(model.getName(), fontSize = 20.sp, fontWeight = FontWeight.Bold,
                                        color = if (isLast) Color.White else Color.Black)
                                    // 次數 | 時間
                                    Text("次數: ${model.getFrequency()} | ${sdf.format(Date(model.getLastUsedTime()))}",
                                        fontSize = 12.sp, color = if (isLast) Color.LightGray else Color.DarkGray)

                                    // 鎖定提示
                                    if (isLockedByOther) {
                                        Text("🔒 ${lock!!.holderDeviceName} 使用中",
                                            fontSize = 11.sp, color = Color(0xFFD32F2F), fontWeight = FontWeight.Bold)
                                    }

                                    // ★★★ 設備名稱列表 ★★★
                                    if (allDevicesUsingThis.isNotEmpty()) {
                                        Spacer(Modifier.height(4.dp))
                                        // 自己
                                        if (myDeviceSelection != null) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Box(modifier = Modifier
                                                    .size(6.dp)
                                                    .background(
                                                        if (isLast) Color.White else Color(0xFF1976D2),
                                                        shape = MaterialTheme.shapes.small
                                                    ))
                                                Spacer(Modifier.width(6.dp))
                                                Text("📱 ${myDeviceSelection.deviceName} (你)",
                                                    fontSize = 11.sp,
                                                    color = if (isLast) Color.White else Color(0xFF1976D2),
                                                    fontWeight = FontWeight.Bold)
                                            }
                                        }
                                        // 其他設備
                                        otherDevicesUsingThis.forEach { device ->
                                            Spacer(Modifier.height(2.dp))
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Box(modifier = Modifier
                                                    .size(6.dp)
                                                    .background(
                                                        if (isLast) Color.White else Color(0xFF4CAF50),
                                                        shape = MaterialTheme.shapes.small
                                                    ))
                                                Spacer(Modifier.width(6.dp))
                                                Text("📱 ${device.deviceName}",
                                                    fontSize = 11.sp,
                                                    color = if (isLast) Color.White else Color(0xFFE65100),
                                                    fontWeight = FontWeight.Bold)
                                            }
                                        }
                                    }

                                    // ☁️ 雲端已有
                                    if (existsInCloud) {
                                        Spacer(Modifier.height(2.dp))
                                        Text("☁️ 雲端已有", fontSize = 10.sp,
                                            color = if (isLast) Color.White else Color(0xFF1976D2))
                                    }
                                }

                                // 橙色點（有其他設備）
                                if (otherDevicesUsingThis.isNotEmpty()) {
                                    Box(modifier = Modifier.size(10.dp).background(Color(0xFFFF9800), shape = MaterialTheme.shapes.small))
                                    Spacer(Modifier.width(8.dp))
                                }

                                // ☁️ 雲端上傳按鈕
                                IconButton(onClick = {
                                    if (isLockedByOther) {
                                        Toast.makeText(context, "🔒 被鎖定中", Toast.LENGTH_SHORT).show()
                                        return@IconButton
                                    }
                                    if (currentRoomCode.isEmpty()) {
                                        Toast.makeText(context, "请先设置房间号", Toast.LENGTH_SHORT).show()
                                        showRoomDialog = true
                                    } else {
                                        val localFile = File(Constant.getBackupPath(isTW), fullName)
                                        if (!localFile.exists()) {
                                            Toast.makeText(context, "本地文件不存在", Toast.LENGTH_SHORT).show()
                                            return@IconButton
                                        }
                                        context.transferProgress = "正在上传 ${model.getName()}..."
                                        context.uploadFullAccountToCloud(currentRoomCode, model, if (isTW) "monst_tw" else "monst_jp", localFile) { success ->
                                            context.transferProgress = ""
                                            Toast.makeText(context, if (success) "已上传到云端" else "上传失败", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }) {
                                    Icon(
                                        imageVector = if (existsInCloud) Icons.Default.CloudDone else Icons.Default.CloudUpload,
                                        contentDescription = "云同步",
                                        tint = if (existsInCloud) Color(0xFF4CAF50) else if (isLast) Color.White else Color.Gray
                                    )
                                }

                                // 本機選中三角
                                if (isLast) Icon(Icons.Default.PlayArrow, null, tint = Color.White)
                            }
                        }
                    }
                }
            }
        }

        // --- 清理本機記錄弹窗 ---
        if (showCleanOwnDialog) {
            AlertDialog(
                onDismissRequest = { showCleanOwnDialog = false },
                title = { Text("清理本機記錄") },
                text = {
                    Column {
                        Text("选择要清理的内容：", fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(12.dp))
                        Button(
                            onClick = {
                                context.clearMyDeviceFromCloud { success ->
                                    Toast.makeText(context, if (success) "✅ 已移除" else "❌ 失敗", Toast.LENGTH_SHORT).show()
                                }
                                showCleanOwnDialog = false
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1976D2))
                        ) {
                            Icon(Icons.Default.CloudOff, null); Spacer(Modifier.width(8.dp))
                            Text("從雲端移除本機")
                        }
                        Spacer(Modifier.height(8.dp))
                        Button(
                            onClick = {
                                AlertDialog.Builder(context)
                                    .setTitle("確認清理")
                                    .setMessage("將刪除本機所有 .bin 檔案。\n\n⚠️ 雲端不受影響")
                                    .setPositiveButton("確定") { _, _ ->
                                        context.clearLocalBackups { count ->
                                            Toast.makeText(context, "✅ 已刪除 $count 個", Toast.LENGTH_LONG).show()
                                            refreshList()
                                        }
                                        showCleanOwnDialog = false
                                    }
                                    .setNegativeButton("取消", null).show()
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F))
                        ) {
                            Icon(Icons.Default.DeleteSweep, null); Spacer(Modifier.width(8.dp))
                            Text("清理本地備份")
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { showCleanOwnDialog = false }) { Text("關閉") } }
            )
        }

        // --- R2 日志弹窗 ---
        if (showR2LogDialog) {
            AlertDialog(
                onDismissRequest = { showR2LogDialog = false },
                title = { Text("R2 日志 (${R2Logger.logs.size})") },
                text = {
                    if (R2Logger.logs.isEmpty()) {
                        Text("暂无日志", color = Color.Gray)
                    } else {
                        Box(modifier = Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState())) {
                            Text(R2Logger.logs.joinToString("\n\n"), fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace, color = Color.Black)
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { showR2LogDialog = false }) { Text("关闭") } },
                dismissButton = {
                    Row {
                        TextButton(onClick = { R2Logger.clear(); showR2LogDialog = false }) { Text("清空") }
                        TextButton(onClick = {
                            val path = R2Logger.saveToFile()
                            Toast.makeText(context, if (path != null) "✅ 已保存:\n$path" else "❌ 失败", Toast.LENGTH_LONG).show()
                        }) { Text("导出", color = Color(0xFF2196F3)) }
                    }
                }
            )
        }

        // --- 设备监控弹窗 ---
        if (showDevicesDialog) {
            AlertDialog(
                onDismissRequest = { showDevicesDialog = false },
                title = { Text("在线设备监控") },
                text = {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        // 顯示所有鎖
                        val locks = context.currentLocks
                        if (locks.isNotEmpty()) {
                            Surface(color = Color(0xFFFFF3E0),
                                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                                shape = MaterialTheme.shapes.medium) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Text("🔒 當前鎖定：", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                    locks.forEach { (accName, lockInfo) ->
                                        val isMine = lockInfo.holderDeviceId == context.myDeviceId
                                        Text("• $accName → ${lockInfo.holderDeviceName}${if (isMine) " (你)" else ""}",
                                            fontSize = 12.sp, color = if (isMine) Color(0xFF1976D2) else Color(0xFFD32F2F))
                                    }
                                }
                            }
                        }

                        if (context.allDeviceSelections.isEmpty()) {
                            Text("目前没有其他设备在线。", color = Color.Gray)
                        } else {
                            context.allDeviceSelections.forEach { device ->
                                val isMe = device.deviceId == context.myDeviceId
                                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.PhoneAndroid, null,
                                        tint = if (isMe) Color(0xFF2196F3) else Color(0xFF4CAF50))
                                    Spacer(Modifier.width(8.dp))
                                    Column {
                                        Text("${device.deviceName}${if (isMe) " (本机)" else ""}",
                                            fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                        Text("正在使用: ${device.selectedAccount}", fontSize = 12.sp, color = Color.Gray)
                                        Text(sdf.format(Date(device.selectedTime)), fontSize = 10.sp, color = Color.LightGray)
                                    }
                                }
                                Divider()
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { showDevicesDialog = false }) { Text("关闭") } }
            )
        }

        // --- 房间号弹窗 ---
        if (showRoomDialog) {
            AlertDialog(
                onDismissRequest = { showRoomDialog = false },
                title = { Text("设置同步房间号") },
                text = {
                    Column {
                        Text("3台设备输入相同的房间号即可同步。", fontSize = 12.sp, color = Color.Gray)
                        Spacer(Modifier.height(8.dp))
                        TextField(value = roomInput, onValueChange = { roomInput = it },
                            singleLine = true, placeholder = { Text("例如 888888") })
                    }
                },
                confirmButton = {
                    Button(onClick = {
                        currentRoomCode = roomInput.trim()
                        prefs.edit().putString("ROOM_CODE", currentRoomCode).apply()
                        showRoomDialog = false
                    }) { Text("保存") }
                },
                dismissButton = { TextButton(onClick = { showRoomDialog = false }) { Text("取消") } }
            )
        }

        // --- 其他弹窗 ---
        if (showRenameDialog) {
            AlertDialog(onDismissRequest = { showRenameDialog = false }, title = { Text("重命名") },
                text = { TextField(value = renameInput, onValueChange = { renameInput = it.replace(Constant.SEPARATOR, "") }, singleLine = true) },
                confirmButton = { Button(onClick = {
                    if (renameInput.trim().isNotEmpty() && !backupList.any { AccountModel.fromFullName(it).getName().equals(renameInput.trim(), true) }) {
                        context.renameAccount(accountToRename, renameInput.trim(), isTW) { refreshList(); showRenameDialog = false }
                    } else { Toast.makeText(context, "名稱重複", Toast.LENGTH_SHORT).show() }
                }) { Text("確定") } })
        }

        if (showAboutDialog) {
            AlertDialog(onDismissRequest = { showAboutDialog = false }, title = { Text("關於") },
                text = { Text("MS管理工具\n\n支援 Android 8.0+\n每帳號獨立鎖 + 冷卻期\n樂觀 UI 更新\n雲端存儲：Cloudflare R2") },
                confirmButton = { TextButton(onClick = { showAboutDialog = false }) { Text("OK") } })
        }

        if (showAddDialog) {
            AlertDialog(onDismissRequest = { showAddDialog = false }, title = { Text("新增") },
                text = { TextField(value = accountNameInput, onValueChange = { accountNameInput = it.replace(Constant.SEPARATOR, "") }, singleLine = true) },
                confirmButton = { Button(onClick = {
                    if (accountNameInput.trim().isNotEmpty() && !backupList.any { AccountModel.fromFullName(it).getName().equals(accountNameInput.trim(), true) }) {
                        context.saveMergedAccount(accountNameInput.trim(), null, isTW) { refreshList(); showAddDialog = false }
                    } else { Toast.makeText(context, "重複", Toast.LENGTH_SHORT).show() }
                }) { Text("確認") } })
        }

        if (showDeleteConfirm) {
            AlertDialog(onDismissRequest = { showDeleteConfirm = false }, title = { Text("刪除") },
                text = { Text("確定刪除？") },
                confirmButton = { Button(colors = ButtonDefaults.buttonColors(containerColor = Color.Red),
                    onClick = { context.deleteAccount(accountToDelete, isTW) { refreshList(); showDeleteConfirm = false } }) { Text("刪除", color = Color.White) } },
                dismissButton = { TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") } })
        }

        if (showResetConfirm) {
            AlertDialog(onDismissRequest = { showResetConfirm = false }, title = { Text("重置顏色") },
                text = { Text("確定重置所有「今日已用」狀態？") },
                confirmButton = { Button(onClick = { context.resetAllColors(isTW) { refreshList() }; showResetConfirm = false }) { Text("確定") } },
                dismissButton = { TextButton(onClick = { showResetConfirm = false }) { Text("取消") } })
        }

        if (showLogDialog) {
            AlertDialog(onDismissRequest = { showLogDialog = false }, title = { Text("最近日志") },
                text = {
                    Box(modifier = Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                        Text(context.lastOperationLog)
                    }
                },
                confirmButton = { TextButton(onClick = { showLogDialog = false }) { Text("关闭") } },
                dismissButton = { TextButton(onClick = { context.lastOperationLog = "暂无日志"; showLogDialog = false }) { Text("清空") } })
        }
    }
}

// ★★★ 切換帳號輔助函數（樂觀更新版）★★★
private fun doSwitch(
    context: MainActivity,
    model: AccountModel,
    fullName: String,
    isTW: Boolean,
    prefs: android.content.SharedPreferences,
    refreshList: () -> Unit
) {
    val localKey = "LAST_${if(isTW) "TW" else "JP"}"

    // 樂觀更新：立即變藍
    prefs.edit()
        .putString(localKey, model.getName())
        .putLong("${localKey}_TIME", System.currentTimeMillis())
        .apply()
    refreshList()

    context.tryLockAndSwitch(fullName, isTW) { success, errorMsg ->
        if (!success && errorMsg.isNotEmpty()) {
            prefs.edit().remove(localKey).apply()
            refreshList()
            android.app.AlertDialog.Builder(context)
                .setTitle("⚠️ 無法切換")
                .setMessage(errorMsg)
                .setPositiveButton("知道了", null)
                .show()
        }
    }
}