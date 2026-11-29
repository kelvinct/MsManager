package com.example.manager

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Process
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreSettings

class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()

        // 1. 初始化 Firebase 基础服务
        FirebaseApp.initializeApp(this)

        if (isMainProcess()) {
            Log.d("MyApp", "主进程 (PID=${Process.myPid()})，初始化 Firestore 并启用持久化")
            // 主进程：正常初始化（默认就带离线持久化）
            FirebaseFirestore.getInstance()
        } else {
            Log.w("MyApp", "非主进程 (PID=${Process.myPid()})，禁用 Firestore 持久化")
            // 非主进程：显式关闭持久化，避免抢 SQLite 锁
            // 注意：必须在第一次使用 Firestore 之前设置
            FirebaseFirestore.getInstance().firestoreSettings =
                FirebaseFirestoreSettings.Builder()
                    .setPersistenceEnabled(false)
                    .build()
        }
    }

    /**
     * 判断当前是否为主进程
     */
    private fun isMainProcess(): Boolean {
        val pid = Process.myPid()
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return am.runningAppProcesses?.any {
            it.pid == pid && it.processName == packageName
        } ?: (applicationInfo.processName == packageName)
    }
}