package com.maxrave.simpmusic.cloud

import com.maxrave.data.io.getHomeFolderPath
import java.io.File
import java.util.UUID

internal actual fun mongoBackupDeviceId(): String {
    val idFile = File(getHomeFolderPath(listOf(".simpmusic")), "mongo_device_id")
    if (idFile.isFile) return idFile.readText().trim()
    return UUID.randomUUID().toString().also(idFile::writeText)
}
