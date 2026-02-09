package com.example.music.core

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class NcmDecryptor {

    companion object {
        private val CORE_KEY = hexStringToByteArray("687A4852416D736F356B496E62617857")
        private val META_KEY = hexStringToByteArray("2331346C6A6B5F215C5D2630553C2728")

        private fun hexStringToByteArray(s: String): ByteArray {
            val len = s.length
            val data = ByteArray(len / 2)
            var i = 0
            while (i < len) {
                data[i / 2] = ((Character.digit(s[i], 16) shl 4) + Character.digit(s[i + 1], 16)).toByte()
                i += 2
            }
            return data
        }
    }

    data class DecryptResult(
        val success: Boolean,
        val outputFile: File? = null,
        val metadata: JsonObject? = null,
        val imageFile: File? = null,
        val error: String? = null
    )

    // inputStream: Source stream from ContentResolver
    // outputDir: Cache directory to write temp files (for tagging)
    // fileName: Original file name (without extension preferred, or full)
    fun decrypt(inputStream: InputStream, outputDir: File, fileNameWithoutExt: String): DecryptResult {
        try {
            inputStream.use { fis ->
                // NOT using fis.channel as InputStream from ContentResolver might not support it directly or efficiently wrap.
                // Using standard reading.
                
                val buffer4 = ByteArray(4)

                // 1. Magic Header "CTCN" (0x43 0x54 0x43 0x4E)
                // Use readFully to ensure we get 4 bytes
                if (readFully(fis, buffer4) != 4) return DecryptResult(false, error = "读取文件头失败")
                
                // Check bytes directly to avoid endianness confusion
                // Allow CTCN (0x43 0x54 0x43 0x4E) or CTEN (0x43 0x54 0x45 0x4E)
                if (buffer4[0] != 0x43.toByte() || buffer4[1] != 0x54.toByte() || 
                    (buffer4[2] != 0x43.toByte() && buffer4[2] != 0x45.toByte()) || 
                    buffer4[3] != 0x4E.toByte()) {
                    val magicHex = buffer4.joinToString("") { "%02x".format(it) }
                    return DecryptResult(false, error = "不是 NCM 文件 (Magic: $magicHex)")
                }

                val isCten = (buffer4[2] == 0x45.toByte()) // 'E' of CTEN

                // 2. Ignore Gap
                // CTCN: 2 bytes
                // CTEN: 6 bytes (FD AM + 2 bytes key-kind?) based on analysis
                val gapSize = if (isCten) 6 else 2
                if (readFully(fis, ByteArray(gapSize)) != gapSize) return DecryptResult(false, error = "读取Gap失败")

                // 3. Key Length
                if (readFully(fis, buffer4) != 4) return DecryptResult(false, error = "读取密钥长度失败")
                val keyLen = ByteBuffer.wrap(buffer4).order(ByteOrder.LITTLE_ENDIAN).getInt()
                
                if (keyLen < 0 || keyLen > 10 * 1024 * 1024) {
                    return DecryptResult(false, error = "密钥长度异常: $keyLen")
                }

                // 4. Key Data
                val keyData = ByteArray(keyLen)
                readFully(fis, keyData)
                for (i in keyData.indices) {
                    keyData[i] = (keyData[i].toInt() xor 0x64).toByte()
                }

                // Decrypt Key using AES
                val aesCipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
                aesCipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(CORE_KEY, "AES"))
                val decryptedKey = aesCipher.doFinal(keyData)

                // Build RC4 Key Box
                val rc4Key = decryptedKey.copyOfRange(17, decryptedKey.size)
                val sBox = IntArray(256)
                for (i in 0..255) sBox[i] = i
                var j = 0
                for (i in 0..255) {
                    j = (j + sBox[i] + rc4Key[i % rc4Key.size].toInt() and 0xFF) and 0xFF
                    val temp = sBox[i]
                    sBox[i] = sBox[j]
                    sBox[j] = temp
                }
                
                val keyStream = ByteArray(256)
                for (i in 0..255) {
                    val index = (sBox[i] + sBox[(i + sBox[i]) and 0xFF]) and 0xFF
                    keyStream[i] = sBox[index].toByte()
                }

                // 5. Meta Info Length
                if (readFully(fis, buffer4) != 4) return DecryptResult(false, error = "读取元数据长度失败")
                val metaLen = ByteBuffer.wrap(buffer4).order(ByteOrder.LITTLE_ENDIAN).getInt()
                if (metaLen < 0 || metaLen > 50 * 1024 * 1024) return DecryptResult(false, error = "元数据长度异常: $metaLen")

                // 6. Meta Info
                var metadata: JsonObject? = null
                if (metaLen > 0) {
                    val metaDataRaw = ByteArray(metaLen)
                    if (readFully(fis, metaDataRaw) != metaLen) return DecryptResult(false, error = "读取元数据失败")
                    for (i in metaDataRaw.indices) {
                        metaDataRaw[i] = (metaDataRaw[i].toInt() xor 0x63).toByte()
                    }
                    
                    val xoredString = String(metaDataRaw, StandardCharsets.UTF_8)
                    val base64Data = if (xoredString.startsWith("163 key(Don't modify):")) {
                         xoredString.substring(22)
                    } else {
                        xoredString
                    }
                    
                    val encryptedMeta = java.util.Base64.getDecoder().decode(base64Data)
                    aesCipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(META_KEY, "AES"))
                    val decryptedMetaBytes = aesCipher.doFinal(encryptedMeta)
                    
                    val jsonStr = String(decryptedMetaBytes, StandardCharsets.UTF_8)
                    val jsonContent = if (jsonStr.startsWith("music:")) jsonStr.substring(6) else jsonStr
                    metadata = Gson().fromJson(jsonContent, JsonObject::class.java)
                }

                // 7. CRC
                if (readFully(fis, buffer4) != 4) return DecryptResult(false, error = "读取CRC失败")

                // 8. Gap
                readFully(fis, ByteArray(5)) // 5 bytes gap

                // 9. Image Size
                if (readFully(fis, buffer4) != 4) return DecryptResult(false, error = "读取图片长度失败")
                val imgLen = ByteBuffer.wrap(buffer4).order(ByteOrder.LITTLE_ENDIAN).getInt()
                if (imgLen < 0 || imgLen > 100 * 1024 * 1024) return DecryptResult(false, error = "图片长度异常: $imgLen")

                // 10. Image Data
                var imageFile: File? = null
                if (imgLen > 0) {
                    val imgData = ByteArray(imgLen)
                    if (readFully(fis, imgData) != imgLen) return DecryptResult(false, error = "读取图片数据失败")
                    
                    // Detect Image Type
                    val ext = if (imgData.size >= 8 && 
                        imgData[0] == 0x89.toByte() && imgData[1] == 0x50.toByte() && 
                        imgData[2] == 0x4E.toByte() && imgData[3] == 0x47.toByte()) {
                        "png"
                    } else {
                        "jpg"
                    }
                    
                    imageFile = File(outputDir, fileNameWithoutExt + "." + ext)
                    FileOutputStream(imageFile).use { it.write(imgData) }
                }

                // 11. Audio Data
                val format = metadata?.get("format")?.asString ?: "mp3"
                val outputFile = File(outputDir, fileNameWithoutExt + "." + format)

                FileOutputStream(outputFile).use { fos ->
                    val buffer = ByteArray(0x8000)
                    var len: Int
                    var totalRead = 0 
                    
                    while (fis.read(buffer).also { len = it } != -1) {
                        for (i in 0 until len) {
                            val keyIndex = (totalRead + i + 1) and 0xFF
                            buffer[i] = (buffer[i].toInt() xor keyStream[keyIndex].toInt()).toByte()
                        }
                        fos.write(buffer, 0, len)
                        totalRead += len
                    }
                }
                return DecryptResult(true, outputFile, metadata, imageFile)
            }
        } catch (t: Throwable) {
            t.printStackTrace()
            return DecryptResult(false, error = "异常: ${t.message}")
        }
    }
    
    private fun readFully(get: InputStream, data: ByteArray): Int {
        var offset = 0
        var remaining = data.size
        while (remaining > 0) {
            val read = get.read(data, offset, remaining)
            if (read < 0) break
            offset += read
            remaining -= read
        }
        return offset
    }
}
