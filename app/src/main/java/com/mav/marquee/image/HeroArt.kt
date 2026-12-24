package com.mav.marquee.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Rect
import android.graphics.RectF
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.security.MessageDigest
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Composite the scrim once per backdrop on a worker. Home then draws one opaque texture, instead of
 * repeatedly blending three full-screen gradients on Mali-G31. Three 1280x720 RGB_565 textures fit
 * within 5.3 MiB; the incoming/outgoing pair is bounded even during rapid focus changes.
 *
 * On disk: the [FULL_FILES] most recently used full-size heroes, the [CONTEXT_FILES] most recently used
 * context backdrops, and the hero of the next cold start, which newer artwork never deletes.
 */
object HeroArt {
    private const val LIMIT = 6 * 1024 * 1024
    private const val FULL_FILES = 8
    private const val CONTEXT_FILES = 16
    private const val CONTEXT_SUFFIX = ".ctx.jpg"
    private const val STALE_TMP_MS = 60 * 60 * 1000L
    /** Holds the startup hero's file name (a hash, never a URL), so the pin outlives the process. */
    private const val PIN_FILE = "startup"
    private val cache = object : LruCache<String, Bitmap>(LIMIT) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val bakeLock = Mutex()
    private lateinit var disk: File
    private val pinLock = Mutex()
    @Volatile private var startupUrl: String? = null
    fun init(ctx: Context) { startupUrl = null; disk = File(ctx.cacheDir, "hero-art-v3").apply { mkdirs() } }
    private fun file(key: String, context: Boolean = false): File =
        File(disk, imageKey(key) + if (context) CONTEXT_SUFFIX else ".jpg")
    private fun cacheKey(key: String, hardware: Boolean) = if (hardware) "$key#hardware" else key
    fun cached(url: String, context: Boolean = false): Bitmap? = cache.get(cacheKey(if (context) "$url#context-v1" else url, MarqueeImages.hardwareBitmaps))

    suspend fun load(url: String, diskOnly: Boolean = false, context: Boolean = false): Bitmap? = withContext(Dispatchers.Default) {
        val key = if (context) "$url#context-v1" else url
        val hardware = MarqueeImages.hardwareBitmaps
        val memoryKey = cacheKey(key, hardware)
        cache.get(memoryKey)?.let { return@withContext it }
        val saved = withContext(Dispatchers.IO) {
            val f = file(key, context)
            runCatching { if (hardware && android.os.Build.VERSION.SDK_INT >= 28) ImageDecoder.decodeBitmap(ImageDecoder.createSource(f)) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_HARDWARE
            } else BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }) }.getOrNull()
                // Age counts from the last use, not from the bake.
                ?.also { f.setLastModified(System.currentTimeMillis()) }
        }
        if (saved != null) { if (!hardware) saved.prepareToDraw(); cache.put(memoryKey, saved); return@withContext saved }
        // Scrim baking uses a software Canvas; only the finished display texture may be hardware.
        val source = (if (context) MarqueeImages.loadFocused(url) else MarqueeImages.load(url, diskOnly = diskOnly, software = true)) ?: return@withContext null
        bakeLock.withLock {
        cache.get(memoryKey)?.let { return@withLock it }
        val bitmap = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.RGB_565)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(source, 0f, 0f, paint)
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        val background = Color.rgb(14, 13, 13)
        fun tint(alpha: Int) = Color.argb(alpha, 14, 13, 13)
        // Hold a legible left column through the entire 480 dp overview; fade into the right art.
        paint.shader = LinearGradient(0f, 0f, w * .9f, 0f,
            intArrayOf(background, tint(245), tint(235), tint(0)), floatArrayOf(0f, .28f, .61f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w * .9f, h, paint)
        paint.shader = LinearGradient(0f, h * .42f, 0f, h,
            intArrayOf(tint(0), tint(184), tint(245)), floatArrayOf(0f, .45f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, h * .42f, w, h, paint)
        paint.shader = LinearGradient(0f, 0f, 0f, h * .16f,
            tint(140), tint(0), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h * .16f, paint)
        if (context) {
            paint.shader = null
            paint.color = tint(140)
            canvas.drawRect(0f, 0f, w, h, paint)
            paint.shader = LinearGradient(0f, h * .5f, 0f, h,
                tint(0), background, Shader.TileMode.CLAMP)
            canvas.drawRect(0f, h * .5f, w, h, paint)
        }
        val displayed = if (hardware && android.os.Build.VERSION.SDK_INT >= 28) {
            val encoded = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, encoded)
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(encoded.toByteArray()))) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_HARDWARE
            }
        } else bitmap.also { it.prepareToDraw() }
        cache.put(memoryKey, displayed)
        MarqueeImages.scope.launch(Dispatchers.IO) {
            runCatching {
                val target = file(key, context)
                val tmp = File.createTempFile("hero", ".tmp", disk)
                try { tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }; tmp.renameTo(target) }
                finally { tmp.delete() }
                trimDisk()
            }
        }
        displayed
        }
    }

    private fun trimDisk() {
        val files = disk.listFiles() ?: return
        val now = System.currentTimeMillis()
        // Left behind when the process is killed during a write.
        files.filter { it.extension == "tmp" && now - it.lastModified() > STALE_TMP_MS }.forEach { it.delete() }
        val pinned = startupUrl?.let { file(it).name } ?: runCatching { File(disk, PIN_FILE).readText() }.getOrNull()
        val (contextArt, heroes) = files.filter { it.extension == "jpg" }.partition { it.name.endsWith(CONTEXT_SUFFIX) }
        dropOldest(contextArt, CONTEXT_FILES)
        dropOldest(heroes.filter { it.name != pinned }, FULL_FILES)
    }
    private fun dropOldest(files: List<File>, keep: Int) {
        // Read each age once: another load may refresh a file while this list is being sorted.
        files.map { it to it.lastModified() }.sortedByDescending { it.second }.drop(keep).forEach { it.first.delete() }
    }

    private suspend fun writePin() = withContext(Dispatchers.IO) {
        pinLock.withLock {
            val name = startupUrl?.let { file(it).name }
            if (name != null) runCatching {
                val pin = File(disk, PIN_FILE)
                if (!pin.exists() || pin.readText() != name) pin.writeText(name)
            }
        }
        Unit
    }

    /** Bake Home's first hero and pin it: it is what the next cold start draws first. */
    fun prefetch(url: String?) {
        if (url == null) return
        startupUrl = url
        MarqueeImages.scope.launch { writePin(); runCatching { load(url) } }
    }
    fun clear() { startupUrl = null; cache.evictAll(); if (::disk.isInitialized) disk.listFiles()?.forEach { it.delete() } }
    fun trim(level: Int) {
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) cache.trimToSize(LIMIT / 3)
    }
}
