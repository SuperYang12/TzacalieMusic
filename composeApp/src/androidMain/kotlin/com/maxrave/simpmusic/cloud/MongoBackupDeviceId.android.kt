package com.maxrave.simpmusic.cloud

import android.content.Context
import org.koin.mp.KoinPlatform.getKoin
import java.util.UUID

internal actual fun mongoBackupDeviceId(): String {
    val idFile = getKoin().get<Context>().noBackupFilesDir.resolve("mongo_device_id")
    if (idFile.isFile) return idFile.readText().trim()
    return UUID.randomUUID().toString().also(idFile::writeText)
}
