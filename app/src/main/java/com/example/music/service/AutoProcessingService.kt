package com.example.music.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.example.music.core.NcmDecryptor
import com.example.music.core.VocalSeparator
import com.example.music.core.MusicTagger
import com.example.music.core.CloudMusicApi
import com.google.gson.JsonObject
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream

class AutoProcessingService : Service() {

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)
    private var wakeLock: PowerManager.WakeLock? = null
    private val api = CloudMusicApi()

    companion object {
        const val CHANNEL_ID = "AutoProcessChannel"
        const val NOTIFICATION_ID = 1
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            createNotificationChannel()
            
            // Acquire WakeLock
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NcmConverter:AutoProcessWakeLock")
            wakeLock?.acquire(10 * 60 * 1000L * 60) // Max 10 hours
            
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFICATION_ID, 
                    createNotification("Service Started", "Waiting for tasks..."),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                )
            } else {
                startForeground(NOTIFICATION_ID, createNotification("Service Started", "Waiting for tasks..."))
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                try {
                    broadcastStatus("服务正在启动...")
                    startProcessing()
                } catch (e: Exception) {
                    e.printStackTrace()
                    broadcastStatus("服务启动失败: ${e.message}")
                }
            }
            ACTION_STOP -> stopSelf()
        }
        return START_STICKY
    }

    private fun startProcessing() {
        serviceScope.launch {
            while (isActive) {
                try {
                    processFiles()
                } catch (e: Exception) {
                    e.printStackTrace()
                    broadcastStatus("处理出错: ${e.message}")
                }
                
                // Wait for next scan
                updateNotification("待机", "等待下一次扫描...", null)
                kotlinx.coroutines.delay(2000) // 2 seconds
            }
            stopSelf()
        }
    }

    private suspend fun processFiles() {
        val prefs = getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        val uriString = prefs.getString("selected_dir_uri", null)
        
        if (uriString == null) {
            updateNotification("闲置", "未选择文件夹")
            return
        }
        
        broadcastStatus("正在读取目录...")
        
        val targetUri = android.net.Uri.parse(uriString)
        val context = applicationContext
        
        val rootDir = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, targetUri)
        if (rootDir == null || !rootDir.isDirectory) {
            updateNotification("错误", "无法访问选定目录")
            return
        }
        
        val allFiles = rootDir.listFiles()
        val ncmFiles = allFiles.filter { it.name?.endsWith(".ncm", ignoreCase = true) == true }
        
        broadcastStatus("发现 ${ncmFiles.size} 个 NCM 文件")
        
        // Find or Create "converted" folder
        var convertedDir = rootDir.findFile("converted")
        if (convertedDir == null) {
            convertedDir = rootDir.createDirectory("converted")
        }
        if (convertedDir == null) {
             updateNotification("Error", "Cannot create 'converted' folder.")
             return
        }
        
        val decryptor = NcmDecryptor()
        val cacheDir = context.cacheDir
        
        val autoConvert = prefs.getBoolean("auto_convert_enabled", false)
        val autoSeparate = prefs.getBoolean("auto_separate_enabled", false)
        
        // 1. NCM Conversion
        if (autoConvert) {
            ncmFiles.forEachIndexed { index, docFile ->
            val fileName = docFile.name ?: return@forEachIndexed
            val nameWithoutExt = fileName.substringBeforeLast(".")
            
            // Check if exists in convertedDir
            if (convertedDir.findFile("$nameWithoutExt.flac") != null || convertedDir.findFile("$nameWithoutExt.mp3") != null) {
                return@forEachIndexed
            }
            
            updateNotification("Converting", "${index + 1}/${ncmFiles.size}: $fileName", fileName)
            broadcastStatus("开始转换: $fileName", refresh = true)
            
            try {
                context.contentResolver.openInputStream(docFile.uri)?.use { inputStream ->
                    // Decrypt to Cache
                    val result = decryptor.decrypt(inputStream, cacheDir, nameWithoutExt)
                    
                    if (result.success && result.outputFile != null && result.outputFile.exists()) {
                         
                         var musicId = result.metadata?.get("musicId")?.asString
                         var musicName = result.metadata?.get("musicName")?.asString
                         var album = result.metadata?.get("album")?.asString
                         var artist: String? = null
                         var coverFile = result.imageFile
                         var lyrics: String? = null

                         try {
                             // Extract Artist
                             if (result.metadata?.has("artist") == true) {
                                 val artistJson = result.metadata.get("artist")
                                 if (artistJson.isJsonArray) {
                                     val sb = StringBuilder()
                                     artistJson.asJsonArray.forEach { 
                                         if (it.isJsonArray && it.asJsonArray.size() > 0) {
                                              val name = it.asJsonArray[0].asString
                                              if (sb.isNotEmpty()) sb.append("/")
                                              sb.append(name)
                                         }
                                     }
                                     artist = sb.toString()
                                 }
                             }
                             broadcastStatus("元数据: $musicName - $artist")
                             
                             // 1. Try fetch lyrics if ID exists
                             if (musicId != null) {
                                 broadcastStatus("正在获取歌词...")
                                 try {
                                     lyrics = api.fetchLyrics(musicId)
                                 } catch (e: Exception) {
                                     e.printStackTrace()
                                 }
                             }
                             
                             // 2. Intelligent Match (Search) if essential info missing
                             if (musicId == null || coverFile == null || lyrics.isNullOrEmpty()) {
                                 broadcastStatus("正在联网智能匹配...")
                                 var searchKeyword = nameWithoutExt.replace(Regex("\\(\\d+\\)"), "").trim()
                                 searchKeyword = searchKeyword.replace(" - ", " ")
                                 
                                 var searchResult = api.search(searchKeyword)
                                 if (searchResult == null && musicName != null) {
                                     searchResult = api.search(musicName)
                                 }
                                 
                                 if (searchResult != null) {
                                     if (musicId == null) musicId = searchResult.id
                                     musicName = searchResult.name
                                     artist = searchResult.artist
                                     album = searchResult.album
                                     
                                     if (coverFile == null && searchResult.picUrl != null) {
                                         broadcastStatus("正在下载封面...")
                                         val dlCover = File(cacheDir, nameWithoutExt + "_cover.jpg")
                                         if (api.downloadImage(searchResult.picUrl, dlCover) && dlCover.exists() && dlCover.length() > 0) {
                                             coverFile = dlCover
                                         }
                                     }
                                     
                                     if (lyrics.isNullOrEmpty()) {
                                         lyrics = api.fetchLyrics(searchResult.id)
                                     }
                                 } else {
                                     broadcastStatus("未找到在线匹配结果")
                                 }
                             }

                             // Apply Tags & Cover
                             val tagger = MusicTagger()
                             tagger.tag(result.outputFile, musicName, artist, album, coverFile, lyrics)
                             
                         } catch (e: Exception) {
                             e.printStackTrace()
                             broadcastStatus("标签/元数据处理失败: ${e.message}")
                         }

                         // Copy to SAF "converted"
                         val mime = if (result.outputFile.extension == "flac") "audio/flac" else "audio/mpeg"
                         val newFile = convertedDir.createFile(mime, result.outputFile.name)
                         
                         if (newFile != null) {
                             context.contentResolver.openOutputStream(newFile.uri)?.use { os ->
                                 result.outputFile.inputStream().copyTo(os)
                             }
                             
                             // Save Lyrics .lrc
                             if (!lyrics.isNullOrEmpty()) {
                                 try {
                                     val lrcName = result.outputFile.nameWithoutExtension + ".lrc"
                                     val lrcFile = convertedDir.createFile("text/plain", lrcName)
                                     if (lrcFile != null) {
                                         context.contentResolver.openOutputStream(lrcFile.uri)?.use { os ->
                                             os.write(lyrics.toByteArray())
                                         }
                                     }
                                 } catch (e: Exception) {
                                     e.printStackTrace()
                                 }
                             }
                         }
                         
                         // Clean cache
                         result.outputFile.delete()
                         result.imageFile?.delete()
                         coverFile?.delete()
                         
                         broadcastStatus("处理完成: ${result.outputFile.name}", refresh = true)
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        }
        
        // 1.5. Process other audio files (FLAC, MP3, M4A) - fetch lyrics/cover and copy to converted
        if (autoConvert) {
            val audioExtensions = listOf(".flac", ".mp3", ".m4a")
            val audioFiles = allFiles.filter { file ->
                val name = file.name?.lowercase() ?: ""
                audioExtensions.any { name.endsWith(it) }
            }
            
            broadcastStatus("发现 ${audioFiles.size} 个音频文件")
            
            audioFiles.forEachIndexed { index, docFile ->
                val fileName = docFile.name ?: return@forEachIndexed
                val nameWithoutExt = fileName.substringBeforeLast(".")
                val extension = fileName.substringAfterLast(".")
                
                // Check if already processed in convertedDir
                if (convertedDir.findFile(fileName) != null) {
                    return@forEachIndexed
                }
                
                updateNotification("处理音频", "${index + 1}/${audioFiles.size}: $fileName", fileName)
                broadcastStatus("正在处理: $fileName", refresh = true)
                
                try {
                    // Copy file to cache for processing
                    val tempFile = File(cacheDir, fileName)
                    context.contentResolver.openInputStream(docFile.uri)?.use { input ->
                        tempFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    
                    // Search for song info online
                    var searchKeyword = nameWithoutExt.replace(Regex("\\(\\d+\\)"), "").trim()
                    searchKeyword = searchKeyword.replace(" - ", " ")
                    
                    broadcastStatus("正在搜索歌曲信息...")
                    val searchResult = api.search(searchKeyword)
                    
                    var lyrics: String? = null
                    var coverFile: File? = null
                    
                    if (searchResult != null) {
                        // Fetch lyrics
                        broadcastStatus("正在获取歌词...")
                        lyrics = api.fetchLyrics(searchResult.id)
                        
                        // Download cover
                        if (searchResult.picUrl != null) {
                            broadcastStatus("正在下载封面...")
                            coverFile = File(cacheDir, "${nameWithoutExt}_cover.jpg")
                            if (!api.downloadImage(searchResult.picUrl, coverFile)) {
                                coverFile = null
                            }
                        }
                        
                        // Tag the file
                        val tagger = MusicTagger()
                        tagger.tag(tempFile, searchResult.name, searchResult.artist, searchResult.album, coverFile, lyrics)
                    }
                    
                    // Copy to converted folder
                    val mimeType = when (extension.lowercase()) {
                        "flac" -> "audio/flac"
                        "mp3" -> "audio/mpeg"
                        "m4a" -> "audio/mp4"
                        else -> "audio/*"
                    }
                    val newFile = convertedDir.createFile(mimeType, fileName)
                    if (newFile != null) {
                        context.contentResolver.openOutputStream(newFile.uri)?.use { os ->
                            tempFile.inputStream().copyTo(os)
                        }
                        
                        // Save .lrc file
                        if (!lyrics.isNullOrEmpty()) {
                            val lrcName = "${nameWithoutExt}.lrc"
                            val lrcFile = convertedDir.createFile("text/plain", lrcName)
                            if (lrcFile != null) {
                                context.contentResolver.openOutputStream(lrcFile.uri)?.use { os ->
                                    os.write(lyrics.toByteArray())
                                }
                            }
                        }
                        
                        broadcastStatus("处理完成: $fileName", refresh = true)
                    }
                    
                    // Cleanup
                    tempFile.delete()
                    coverFile?.delete()
                    
                } catch (e: Exception) {
                    e.printStackTrace()
                    broadcastStatus("处理失败: ${e.message}")
                }
            }
        }
        
        // 2. Vocal Separation
        if (autoSeparate) {
            val audioFiles = convertedDir.listFiles().filter { 
                 val name = it.name?.lowercase() ?: ""
                 (name.endsWith(".mp3") || name.endsWith(".flac") || name.endsWith(".wav")) && !name.contains("instrumental")
            }
            
            // Create separator once for all files
            val separator = try {
                VocalSeparator(context)
            } catch (e: Exception) {
                e.printStackTrace()
                broadcastStatus("无法初始化分离器: ${e.message}")
                null
            }
            
            if (separator != null) {
                audioFiles.forEachIndexed { index, docFile ->
                    val fileName = docFile.name ?: return@forEachIndexed
                    val nameWithoutExt = fileName.substringBeforeLast(".")
                    val instName = "${nameWithoutExt}_instrumental.wav"
                    
                    if (convertedDir.findFile(instName) != null) return@forEachIndexed
                    
                    updateNotification("Separating", "${index + 1}/${audioFiles.size}: $fileName", fileName)
                    broadcastStatus("开始分离: $fileName", refresh = true)
                    
                    try {
                        // Copy to Cache for processing
                        val tempSource = File(cacheDir, fileName)
                        context.contentResolver.openInputStream(docFile.uri)?.use { input ->
                            tempSource.outputStream().use { output -> input.copyTo(output) }
                        }
                        
                        // Separate with error handling
                        val resultFile = runCatching {
                            kotlinx.coroutines.runBlocking {
                                separator.separate(tempSource, cacheDir)
                            }
                        }.onFailure { 
                            it.printStackTrace()
                            broadcastStatus("分离失败: ${it.message}")
                        }.getOrNull()
                        
                        if (resultFile != null && resultFile.exists()) {
                             // Tagging (Copy from source)
                             try {
                                 val tagger = MusicTagger()
                                 tagger.copyTags(tempSource, resultFile)
                             } catch (e: Exception) {
                                 e.printStackTrace()
                             }
                             
                             // Save to SAF
                             val newFile = convertedDir.createFile("audio/wav", instName)
                             if (newFile != null) {
                                 context.contentResolver.openOutputStream(newFile.uri)?.use { os ->
                                     resultFile.inputStream().copyTo(os)
                                 }
                             }
                             
                             resultFile.delete()
                             
                             broadcastStatus("伴奏生成完成: $instName", refresh = true)
                        }
                        tempSource.delete()
                    } catch (e: Exception) {
                        e.printStackTrace()
                        broadcastStatus("处理出错: ${e.message}")
                    }
                }
            }
        }


    }

    private fun broadcastStatus(status: String, refresh: Boolean = false) {
        val intent = Intent("com.example.music.AUTO_PROCESS_UPDATE")
        intent.setPackage(packageName)
        intent.putExtra("status", status)
        if (refresh) intent.putExtra("trigger_refresh", true)
        sendBroadcast(intent)
    }

    private fun updateNotification(title: String, content: String, fileName: String? = null) {
        val notification = createNotification(title, content)
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, notification)
        
        val intent = Intent("com.example.music.AUTO_PROCESS_UPDATE")
        intent.setPackage(packageName)
        intent.putExtra("status", "$title: $content")
        if (fileName != null) {
            intent.putExtra("fileName", fileName)
            intent.putExtra("rawStatus", title) 
        }
        sendBroadcast(intent)
    }

    private fun createNotification(title: String, content: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(android.R.drawable.ic_media_play) 
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Auto Processing Service",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        wakeLock?.release()
    }
}
