package com.example.music.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.mutableStateListOf
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.music.core.CloudMusicApi
import com.example.music.core.MusicTagger
import com.example.music.core.NcmDecryptor
import com.example.music.service.AutoProcessingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream

data class FileItem(
    val uri: Uri,
    val name: String,
    val nameWithoutExt: String,
    var status: String = "就绪", // Ready
    val progress: Float = 0f
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow("请选择包含 NCM 文件的文件夹")
    val uiState = _uiState.asStateFlow()

    private val _processStatus = MutableStateFlow("")
    val processStatus = _processStatus.asStateFlow()

    private val _fileList = mutableStateListOf<FileItem>()
    val fileList: List<FileItem> get() = _fileList

    // Auto Run State
    private val _isAutoConvertEnabled = MutableStateFlow(false)
    val isAutoConvertEnabled = _isAutoConvertEnabled.asStateFlow()

    private val _isAutoSeparateEnabled = MutableStateFlow(false)
    val isAutoSeparateEnabled = _isAutoSeparateEnabled.asStateFlow()

    private val decryptor = NcmDecryptor()
    private val api = CloudMusicApi()
    private val tagger = MusicTagger()
    
    private var selectedDirUri: Uri? = null

    private val statusReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val status = intent?.getStringExtra("status")
            val fileName = intent?.getStringExtra("fileName") // e.g. "Song.ncm"
            val rawStatus = intent?.getStringExtra("rawStatus") // "Converting"
            val triggerRefresh = intent?.getBooleanExtra("trigger_refresh", false) ?: false
            
            if (triggerRefresh && selectedDirUri != null) {
                scanFiles(selectedDirUri!!)
            }
            
            if (status != null) {
                _processStatus.value = status
            }
            
            if (fileName != null && rawStatus != null) {
                // Find item and update status
                val index = _fileList.indexOfFirst { it.name == fileName }
                if (index != -1) {
                    val currentItem = _fileList[index]
                    // Clean up raw status for display? "Converting" -> "正在转换"
                    // Service sends "Converting", "Separating"
                    val displayStatus = when {
                        rawStatus.contains("Converting", ignoreCase = true) -> "正在自动转换..."
                        rawStatus.contains("Separating", ignoreCase = true) -> "正在自动分离人声..."
                        else -> rawStatus
                    }
                    _fileList[index] = currentItem.copy(status = displayStatus)
                }
            }
        }
    }

    init {
        // Load preference
        val prefs = application.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        _isAutoConvertEnabled.value = prefs.getBoolean("auto_convert_enabled", false)
        _isAutoSeparateEnabled.value = prefs.getBoolean("auto_separate_enabled", false)
        
        val uriString = prefs.getString("selected_dir_uri", null)
        if (uriString != null) {
            try {
                val uri = Uri.parse(uriString)
                // Verify permission persistence
                val context = getApplication<Application>()
                val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                context.contentResolver.takePersistableUriPermission(uri, takeFlags)
                selectedDirUri = uri
                scanFiles(uri)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        
        // Register Status Receiver
        val filter = android.content.IntentFilter("com.example.music.AUTO_PROCESS_UPDATE")
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            application.registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            application.registerReceiver(statusReceiver, filter)
        }

        if (_isAutoConvertEnabled.value || _isAutoSeparateEnabled.value) {
            startAutoProcessingService()
        }
    }
    
    override fun onCleared() {
        super.onCleared()
        getApplication<Application>().unregisterReceiver(statusReceiver)
    }

    fun toggleAutoConvert(enabled: Boolean) {
        _isAutoConvertEnabled.value = enabled
        val prefs = getApplication<Application>().getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("auto_convert_enabled", enabled).apply()
        updateServiceState()
    }

    fun toggleAutoSeparate(enabled: Boolean) {
        _isAutoSeparateEnabled.value = enabled
        val prefs = getApplication<Application>().getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("auto_separate_enabled", enabled).apply()
        updateServiceState()
    }

    private fun updateServiceState() {
        if (_isAutoConvertEnabled.value || _isAutoSeparateEnabled.value) {
            startAutoProcessingService()
        } else {
            stopAutoProcessingService()
        }
    }

    private fun startAutoProcessingService() {
        if (selectedDirUri == null) return // Cannot start without directory
        
        val context = getApplication<Application>()
        val intent = Intent(context, AutoProcessingService::class.java)
        intent.action = AutoProcessingService.ACTION_START
        intent.putExtra("TARGET_URI", selectedDirUri.toString())
        
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }
    
    private fun stopAutoProcessingService() {
        val context = getApplication<Application>()
        val intent = Intent(context, AutoProcessingService::class.java)
        intent.action = AutoProcessingService.ACTION_STOP
        context.startService(intent)
    }

    fun setDirectory(uri: Uri) {
        selectedDirUri = uri
        
        // Persist URI
        val prefs = getApplication<Application>().getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("selected_dir_uri", uri.toString()).apply()
        
        scanFiles(uri)
        
        // If auto run enabled, restart service with new URI?
        if (_isAutoConvertEnabled.value || _isAutoSeparateEnabled.value) {
            startAutoProcessingService()
        }
    }

    private fun scanFiles(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>().applicationContext
            val documentFile = DocumentFile.fromTreeUri(context, uri)
            
            val newFiles = mutableListOf<FileItem>()
            
            if (documentFile != null && documentFile.isDirectory) {
                // Scan for NCM and other audio files
                val audioExtensions = listOf(".ncm", ".flac", ".mp3", ".m4a")
                val files = documentFile.listFiles().filter { file ->
                    val name = file.name?.lowercase() ?: ""
                    audioExtensions.any { name.endsWith(it) }
                }
                
                // Check converted folder for existing files
                val convertedDir = documentFile.findFile("converted")
                
                files.forEach { 
                    val name = it.name ?: "Unknown"
                    val nameWithoutExt = name.substringBeforeLast(".")
                    val ext = name.substringAfterLast(".").lowercase()
                    
                    // Determine status based on converted folder contents
                    val status = if (convertedDir != null) {
                        // For NCM files, check for converted output
                        if (ext == "ncm") {
                            val hasFlac = convertedDir.findFile("$nameWithoutExt.flac") != null
                            val hasMp3 = convertedDir.findFile("$nameWithoutExt.mp3") != null
                            if (hasFlac || hasMp3) "已存在" else "就绪"
                        } else {
                            // For other audio files, check if same file exists in converted
                            if (convertedDir.findFile(name) != null) "已存在" else "就绪"
                        }
                    } else {
                        "就绪"
                    }
                    
                    newFiles.add(FileItem(it.uri, name, nameWithoutExt, status)) 
                }
            }
            
            // Switch to Main thread for Compose state modifications
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                _fileList.clear()
                _fileList.addAll(newFiles)
                
                if (newFiles.isNotEmpty()) {
                    _uiState.value = "发现 ${newFiles.size} 个音频文件"
                } else if (documentFile == null || !documentFile!!.isDirectory) {
                    _uiState.value = "无法读取文件夹"
                } else {
                    _uiState.value = "该文件夹下没有音频文件"
                }
            }
        }
    }

    private val separator by lazy { com.example.music.core.VocalSeparator(getApplication()) }

    fun generateAccompaniment(item: FileItem) {
        if (selectedDirUri == null) return
        
        viewModelScope.launch(Dispatchers.IO) {
            val index = _fileList.indexOf(item)
            if (index == -1) return@launch
            
            updateItemStatus(index, item.copy(status = "准备生成伴奏..."))
            
            val context = getApplication<Application>().applicationContext
            val rootDir = DocumentFile.fromTreeUri(context, selectedDirUri!!)
            val targetDir = rootDir?.findFile("converted")
            
            if (targetDir == null) {
                updateItemStatus(index, item.copy(status = "错误: 找不到 converted 文件夹"))
                return@launch
            }

            // Check if instrumental already exists
            val expectedName = "${item.nameWithoutExt}_instrumental.wav"
            if (targetDir.findFile(expectedName) != null) {
                updateItemStatus(index, item.copy(status = "伴奏已存在"))
                return@launch
            }
            
            // Find source file (FLAC preferred, then MP3)
            val baseName = item.nameWithoutExt
            var sourceFileDoc = targetDir.findFile("$baseName.flac")
            if (sourceFileDoc == null) sourceFileDoc = targetDir.findFile("$baseName.mp3")
            
            if (sourceFileDoc == null) {
                updateItemStatus(index, item.copy(status = "错误: 请先转换歌曲"))
                return@launch
            }
            
            try {
                // We need a File object for MediaExtractor, but SAF gives Uri. 
                // We must copy to cache for processing.
                val cacheDir = context.cacheDir
                val tempSource = File(cacheDir, sourceFileDoc.name!!)
                
                // Copy to cache
                context.contentResolver.openInputStream(sourceFileDoc.uri)?.use { input ->
                    tempSource.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                
                updateItemStatus(index, item.copy(status = "正在分离人声 (MDX-Net)... 此过程耗时较长"))
                
                // Run Separation
                // Output will be in cacheDir
                val instFile = separator.separate(tempSource, cacheDir)
                
                if (instFile != null && instFile.exists()) {
                     updateItemStatus(index, item.copy(status = "写入伴奏标签..."))
                     
                     // Copy Tags from TempSource to InstFile
                     try {
                         val sourceAudio = org.jaudiotagger.audio.AudioFileIO.read(tempSource)
                         val sourceTag = sourceAudio.tag
                         
                         val instAudio = org.jaudiotagger.audio.AudioFileIO.read(instFile)
                         if (sourceTag != null) {
                             instAudio.tag = sourceTag 
                             instAudio.tag.setField(org.jaudiotagger.tag.FieldKey.TITLE, sourceTag.getFirst(org.jaudiotagger.tag.FieldKey.TITLE) + " (Instrumental)")
                             instAudio.commit()
                         }
                     } catch (e: Exception) {
                         e.printStackTrace()
                     }
                     
                     // Save to "converted" folder
                     updateItemStatus(index, item.copy(status = "保存伴奏..."))
                     val newFile = targetDir.createFile("audio/wav", instFile.name) // or flac/mp3, separate outputs wav
                     
                     if (newFile != null) {
                        context.contentResolver.openOutputStream(newFile.uri)?.use { os ->
                            instFile.inputStream().use { input ->
                                input.copyTo(os)
                            }
                        }
                        updateItemStatus(index, item.copy(status = "伴奏生成完成"))
                     } else {
                         updateItemStatus(index, item.copy(status = "错误: 无法保存伴奏文件"))
                     }
                     
                     // Cleanup
                     tempSource.delete()
                     instFile.delete()
                } else {
                    updateItemStatus(index, item.copy(status = "伴奏生成失败"))
                }
                
            } catch (e: Exception) {
                updateItemStatus(index, item.copy(status = "错误: ${e.message}"))
                e.printStackTrace()
            }
        }
    }
    fun startConversion() {
        if (selectedDirUri == null) return
        
        viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>().applicationContext
            val cacheDir = context.cacheDir
            
            // 1. Get/Create Output Directory "converted"
            val rootDir = DocumentFile.fromTreeUri(context, selectedDirUri!!)
            var targetDir = rootDir?.findFile("converted")
            if (targetDir == null) {
                targetDir = rootDir?.createDirectory("converted")
            }
            
            if (targetDir == null) {
                _uiState.value = "错误: 无法创建输出文件夹 'converted'"
                return@launch
            }
            
            _fileList.forEachIndexed { index, item ->
                if (item.status == "完成") return@forEachIndexed
                
                // 2. Check if file already exists in output dir
                val existingFlac = targetDir.findFile(item.nameWithoutExt + ".flac")
                val existingMp3 = targetDir.findFile(item.nameWithoutExt + ".mp3")
                
                if (existingFlac != null || existingMp3 != null) {
                    updateItemStatus(index, item.copy(status = "已存在，跳过"))
                    return@forEachIndexed
                }
                
                updateItemStatus(index, item.copy(status = "正在解密..."))
                
                try {
                    val inputStream = context.contentResolver.openInputStream(item.uri)
                    if (inputStream == null) {
                        updateItemStatus(index, item.copy(status = "错误: 无法读取文件"))
                        return@forEachIndexed
                    }

                    val result = decryptor.decrypt(inputStream, cacheDir, item.nameWithoutExt)
                    
                    if (result.success && result.outputFile != null) {
                        
                        // Metadata Strategy
                        var musicId = result.metadata?.get("musicId")?.asString
                        var musicName = result.metadata?.get("musicName")?.asString
                        var artist = extractArtist(result.metadata)
                        var album = result.metadata?.get("album")?.asString
                        var coverFile = result.imageFile
                        var lyrics: String? = null
                        
                        // 1. Try fetch lyrics if ID exists
                        if (musicId != null) {
                            updateItemStatus(index, item.copy(status = "正在获取歌词..."))
                            lyrics = api.fetchLyrics(musicId)
                        }

                        // 2. If essential info missing (Lyrics, Cover, ID), SEARCH
                        if (musicId == null || coverFile == null || lyrics.isNullOrEmpty()) {
                             updateItemStatus(index, item.copy(status = "正在联网智能匹配..."))
                             
                             // Clean filename: "File (1)" -> "File"
                             var cleanName = item.nameWithoutExt.replace(Regex("\\(\\d+\\)"), "").trim()
                             // "Artist - Song" -> "Artist Song"
                             val searchKeyword = cleanName.replace(" - ", " ")
                             
                             // Try search
                             var searchResult = api.search(searchKeyword)
                             
                             // Fallback: Try searching just the song title if "Artist Song" failed
                             if (searchResult == null && musicName != null) {
                                  searchResult = api.search(musicName)
                             }
                             
                             if (searchResult != null) {
                                 // Update incomplete info
                                 if (musicId == null) musicId = searchResult.id
                                 // Always update text metadata from online if we searched (usually better)
                                 musicName = searchResult.name
                                 artist = searchResult.artist
                                 album = searchResult.album
                                 
                                 // Try download cover if missing
                                 if (coverFile == null && searchResult.picUrl != null) {
                                     updateItemStatus(index, item.copy(status = "正在下载封面..."))
                                     val dlCover = File(cacheDir, item.nameWithoutExt + "_cover.jpg")
                                     if (api.downloadImage(searchResult.picUrl, dlCover) && dlCover.exists() && dlCover.length() > 0) {
                                         coverFile = dlCover
                                     } else {
                                        updateItemStatus(index, item.copy(status = "警告: 封面下载失败"))
                                     }
                                 }
                                 
                                 // Retry lyrics fetch with new ID
                                 if (lyrics.isNullOrEmpty()) {
                                     lyrics = api.fetchLyrics(searchResult.id)
                                 }
                             } else {
                                 updateItemStatus(index, item.copy(status = "警告: 未找到在线匹配结果"))
                             }
                        }
                        
                        if (lyrics == null) {
                            updateItemStatus(index, item.copy(status = "警告: 未找到歌词"))
                        }
                        
                        // 3. Final Tagging
                        updateItemStatus(index, item.copy(status = "写入标签..."))
                        
                        try {
                            tagger.tag(
                                result.outputFile,
                                title = musicName,
                                artist = artist,
                                album = album,
                                cover = coverFile,
                                lyrics = lyrics
                            )
                        } catch (e: Exception) {
                            updateItemStatus(index, item.copy(status = "标签错误: ${e.message}"))
                        }
                        
                        // Copy Music File back to SAF (Subfolder)
                        updateItemStatus(index, item.copy(status = "保存中..."))
                        // targetDir is already resolved to "converted" folder
                        
                        val mimeType = if (result.outputFile.extension == "flac") "audio/flac" else "audio/mpeg"
                        
                        val newFile = targetDir.createFile(mimeType, result.outputFile.name)
                        
                        if (newFile != null) {
                            context.contentResolver.openOutputStream(newFile.uri)?.use { os ->
                                result.outputFile.inputStream().use { msgIs ->
                                    msgIs.copyTo(os)
                                }
                            }
                            
                            // Save Lyrics .lrc
                            if (!lyrics.isNullOrEmpty()) {
                                try {
                                    val lrcName = result.outputFile.nameWithoutExtension + ".lrc"
                                    val lrcFile = targetDir.createFile("text/plain", lrcName)
                                    if (lrcFile != null) {
                                        context.contentResolver.openOutputStream(lrcFile.uri)?.use { os ->
                                            os.write(lyrics.toByteArray())
                                        }
                                    }
                                } catch (e: Exception) {
                                    e.printStackTrace()
                                }
                            }
                            
                            updateItemStatus(index, item.copy(status = "完成"))
                        } else {
                            updateItemStatus(index, item.copy(status = "错误: 无法创建目标文件"))
                        }
                        
                        // Cleanup
                        result.outputFile.delete()
                        result.imageFile?.delete()
                        if (coverFile != result.imageFile) coverFile?.delete()
                        
                    } else {
                        updateItemStatus(index, item.copy(status = "错误: ${result.error}"))
                    }
                } catch (t: Throwable) {
                    updateItemStatus(index, item.copy(status = "错误: ${t.message}"))
                    t.printStackTrace()
                }
            }
            _uiState.value = "所有任务完成"
        }
    }
    
    private suspend fun updateItemStatus(index: Int, newItem: FileItem) {
        // Safe update on Main Thread? 
        // mutableStateListOf is thread-safe for reading but updates should be careful
        // Since we are in suspend function context of viewModelScope (Main immediate usually?), NO.
        // viewModelScope.launch(Dispatchers.IO) runs on IO.
        // We need to switch to Main to update StateList? 
        // SnapshotStateList: "Write can be done from any thread". BUT better be safe.
        withContext(Dispatchers.Main) {
             try {
                 if (index < _fileList.size) {
                     _fileList[index] = newItem
                 }
             } catch (e: Exception) {
                 e.printStackTrace()
             }
        }
    }
    // Helper needed for Dispatchers.Main
    private suspend fun <T> withContext(dispatcher: kotlinx.coroutines.CoroutineDispatcher, block: suspend () -> T): T {
        return kotlinx.coroutines.withContext(dispatcher) { block() }
    }


    private fun extractArtist(json: com.google.gson.JsonObject?): String? {
        if (json == null) return null
        try {
            val artists = json.getAsJsonArray("artist")
            if (artists != null && artists.size() > 0) {
                val firstArtist = artists.get(0).asJsonArray
                return firstArtist.get(0).asString
            }
        } catch (e: Exception) {
            // varied format
        }
        return null
    }
}
