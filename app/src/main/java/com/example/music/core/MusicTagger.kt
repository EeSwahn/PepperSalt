package com.example.music.core
 
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.TagOptionSingleton


import java.io.ByteArrayOutputStream
import java.io.File

class MusicTagger {
    fun tag(file: File, title: String?, artist: String?, album: String?, cover: File?, lyrics: String?) {
        try {
            TagOptionSingleton.getInstance().isAndroid = true
            
            val audioFile = AudioFileIO.read(file)
            
            if (file.extension.equals("mp3", ignoreCase = true)) {
                audioFile.tag = audioFile.createDefaultTag() // Force new tag
                if (audioFile is org.jaudiotagger.audio.mp3.MP3File) {
                    audioFile.iD3v2Tag = org.jaudiotagger.tag.id3.ID3v23Tag()
                }
            }

            val tag = audioFile.tagAndConvertOrCreateAndSetDefault
            
            if (!title.isNullOrEmpty()) tag.setField(FieldKey.TITLE, title)
            if (!artist.isNullOrEmpty()) tag.setField(FieldKey.ARTIST, artist)
            if (!album.isNullOrEmpty()) tag.setField(FieldKey.ALBUM, album)
            
            if (!lyrics.isNullOrEmpty()) {
                try {
                    tag.setField(FieldKey.LYRICS, lyrics)
                    
                    // Specific handling for FLAC to ensure compatibility
                    if (tag is org.jaudiotagger.tag.flac.FlacTag) {
                        try {
                            tag.vorbisCommentTag.setField("LYRICS", lyrics)
                            tag.vorbisCommentTag.setField("UNSYNCEDLYRICS", lyrics)
                        } catch (e: Exception) {
                           // Ignore
                        }
                    }
                } catch (e: Exception) {
                    // Ignore duplicate field errors
                }
            }
            
            if (cover != null && cover.exists() && cover.length() > 0) {
                 try {
                     // 1. Decode generic image (supports WebP, PNG, JPG)
                     val bitmap = BitmapFactory.decodeFile(cover.absolutePath)
                     
                     if (bitmap != null) {
                         // 2. Re-encode to standard JPEG
                         val stream = ByteArrayOutputStream()
                         bitmap.compress(Bitmap.CompressFormat.JPEG, 90, stream)
                         val jpegData = stream.toByteArray()
                         
                         // 3. Create SafeArtwork manually (avoid StandardArtwork which uses ImageIO)
                         val artwork = SafeArtwork()
                         artwork.binaryData = jpegData
                         artwork.mimeType = "image/jpeg"
                         artwork.pictureType = 3 // Cover Front
                         artwork.description = "Cover (front)"
                         
                         tag.deleteArtworkField()
                         tag.setField(artwork)
                         
                         bitmap.recycle() // Clean up
                     } else {
                         // Fallback
                     }
                 } catch (e: Exception) {
                     e.printStackTrace()
                 }
            }
            
            audioFile.commit()
        } catch (e: Exception) {
            e.printStackTrace()
            throw e
        }
    }

    /**
     * Copies all tags (Title, Artist, Album, Lyrics, Cover) from sourceFile to destFile.
     */
    fun copyTags(sourceFile: File, destFile: File) {
        try {
            val sourceAudio = AudioFileIO.read(sourceFile)
            val sourceTag = sourceAudio.tag ?: return

            val destAudio = AudioFileIO.read(destFile)
            // Ensure dest has a tag container
             if (destFile.extension.equals("mp3", ignoreCase = true)) {
                if (destAudio is org.jaudiotagger.audio.mp3.MP3File && !destAudio.hasID3v2Tag()) {
                    destAudio.iD3v2Tag = org.jaudiotagger.tag.id3.ID3v23Tag()
                }
            }
            val destTag = destAudio.tagAndConvertOrCreateAndSetDefault

            // Copy Basic Fields
            val title = sourceTag.getFirst(FieldKey.TITLE)
            val artist = sourceTag.getFirst(FieldKey.ARTIST)
            val album = sourceTag.getFirst(FieldKey.ALBUM)
            val lyrics = sourceTag.getFirst(FieldKey.LYRICS)
            
            if (title.isNotEmpty()) destTag.setField(FieldKey.TITLE, "$title (Instrumental)")
            else destTag.setField(FieldKey.TITLE, destFile.nameWithoutExtension) 
            
            if (artist.isNotEmpty()) destTag.setField(FieldKey.ARTIST, artist)
            if (album.isNotEmpty()) destTag.setField(FieldKey.ALBUM, album)
            
            if (lyrics.isNotEmpty()) {
                try {
                     destTag.setField(FieldKey.LYRICS, lyrics)
                     
                     // Salt Player / FLAC Compatibility
                     if (destTag is org.jaudiotagger.tag.flac.FlacTag) {
                        try {
                            destTag.vorbisCommentTag.setField("LYRICS", lyrics)
                            destTag.vorbisCommentTag.setField("UNSYNCEDLYRICS", lyrics)
                        } catch (e: Exception) {}
                     }
                } catch (e: Exception) {}
            }

            // Copy Artwork SAFELY
            val artworkList = sourceTag.artworkList
            if (artworkList != null && artworkList.isNotEmpty()) {
                try {
                    destTag.deleteArtworkField()
                    // Get raw data from source - Jaudiotagger's Artwork object holds binary data
                    val sourceArt = artworkList[0]
                    val binaryData = sourceArt.binaryData
                    
                    if (binaryData != null && binaryData.isNotEmpty()) {
                        // Create NEW SafeArtwork to avoid sharing reference or using weird implementation
                        val safeOne = SafeArtwork()
                        safeOne.binaryData = binaryData
                        safeOne.mimeType = sourceArt.mimeType
                        safeOne.pictureType = sourceArt.pictureType
                        safeOne.description = sourceArt.description
                        
                        destTag.setField(safeOne)
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            destAudio.commit()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}

// Custom implementation to avoid AWT/ImageIO dependency in StandardArtwork
class SafeArtwork : org.jaudiotagger.tag.images.Artwork {
    private var binaryData: ByteArray? = null
    private var mimeType: String = ""
    private var description: String = ""
    private var pictureType: Int = -1
    private var isLinked: Boolean = false
    private var imageUrl: String = ""
    private var width: Int = 0
    private var height: Int = 0

    override fun getBinaryData(): ByteArray? = binaryData
    override fun setBinaryData(imageData: ByteArray?) { this.binaryData = imageData }
    override fun getMimeType(): String = mimeType
    override fun setMimeType(mimeType: String?) { this.mimeType = mimeType ?: "" }
    override fun getDescription(): String = description
    override fun setDescription(description: String?) { this.description = description ?: "" }
    override fun getPictureType(): Int = pictureType
    override fun setPictureType(pictureType: Int) { this.pictureType = pictureType }
    override fun isLinked(): Boolean = isLinked
    override fun setLinked(linked: Boolean) { isLinked = linked }
    override fun getImageUrl(): String = imageUrl
    override fun setImageUrl(imageUrl: String?) { this.imageUrl = imageUrl ?: "" }
    override fun getWidth(): Int = width
    override fun setWidth(width: Int) { this.width = width }
    override fun getHeight(): Int = height
    override fun setHeight(height: Int) { this.height = height }
    
    // Mock AWT methods - DO NOT CALL THESE or use types
    
    override fun getImage(): Any? = null
    // override fun setImage(image: Any?) { } // Not in interface apparently

    override fun setImageFromData(): Boolean {
        // Stub: do nothing or just return true if binaryData is set
        return binaryData != null && binaryData!!.isNotEmpty()
    }

    override fun setFromFile(file: java.io.File?) {
        // Stub: do nothing, we set binaryData directly
    }

    override fun setFromMetadataBlockDataPicture(p0: org.jaudiotagger.audio.flac.metadatablock.MetadataBlockDataPicture?) {
        // Stub
    }
}
