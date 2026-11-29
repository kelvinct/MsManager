package com.example.manager

import android.os.Environment

object Constant {
    const val DATA10 = "data10.bin"
    const val DATA13 = "data13.bin"
    const val SEPARATOR = "%%"

    // 🔥 修复：将 /data/data 改为 /data/user/0
    // 🔥 统一改回 /data/data/
    fun getSourcePath(isTW: Boolean) = if (isTW)
        "/data/data/jp.co.mixi.monsterstrikeTW" else "/data/data/jp.co.mixi.monsterstrike"

    fun getBackupPath(isTW: Boolean) =
        "${Environment.getExternalStorageDirectory()}/msaccount2/${if (isTW) "tw" else "jp"}"

}