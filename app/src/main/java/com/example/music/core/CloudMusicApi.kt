package com.example.music.core

import okhttp3.OkHttpClient
import okhttp3.Request
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.File
import java.io.FileOutputStream

class CloudMusicApi {
    private val client = OkHttpClient()
    private val gson = Gson()
    
    // User-Agent is critical
    private val userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/90.0.4430.212 Safari/537.36"

    data class MusicInfo(val id: String, val name: String, val artist: String, val album: String, val picUrl: String?)

    fun fetchLyrics(musicId: String): String? {
        val url = "https://music.163.com/api/song/lyric?os=pc&id=$musicId&lv=-1&kv=-1&tv=-1"
        try {
            val json = getJson(url) ?: return null
            val lrc = json.getAsJsonObject("lrc")
            return lrc?.get("lyric")?.asString
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        }
    }

    fun search(keyword: String): MusicInfo? {
        // limit=1, type=1 (song)
        val url = "https://music.163.com/api/search/get/web?csrf_token=&hlt=012&os=pc&type=1&s=$keyword&limit=1&offset=0&total=true"
        try {
            val json = getJson(url) ?: return null
            val result = json.getAsJsonObject("result")
            val songs = result?.getAsJsonArray("songs")
            
            if (songs != null && songs.size() > 0) {
                val song = songs.get(0).getAsJsonObject()
                val id = song.get("id").asString
                val name = song.get("name").asString
                
                // Artists
                val artists = song.getAsJsonArray("artists")
                val artistName = if (artists != null && artists.size() > 0) {
                    artists.get(0).getAsJsonObject().get("name").asString
                } else "Unknown"
                
                // Album
                val albumObj = song.getAsJsonObject("album")
                val albumName = albumObj?.get("name")?.asString ?: "Unknown"
                val picUrl = albumObj?.get("picUrl")?.asString

                return MusicInfo(id, name, artistName, albumName, picUrl)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return null
    }

    fun downloadImage(url: String, destFile: File): Boolean {
        if (url.isEmpty()) return false
        val secureUrl = if (url.startsWith("http:")) url.replace("http:", "https:") else url
        val request = Request.Builder().url(secureUrl).header("User-Agent", userAgent).build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return false
                val body = response.body?.byteStream() ?: return false
                FileOutputStream(destFile).use { fos ->
                    body.copyTo(fos)
                }
                return true
            }
        } catch (e: Exception) {
            e.printStackTrace()
            return false
        }
    }

    private fun getJson(url: String): JsonObject? {
        val request = Request.Builder().url(url).header("User-Agent", userAgent).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body?.string() ?: return null
            return gson.fromJson(body, JsonObject::class.java)
        }
    }
}
