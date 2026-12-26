package com.mav.marquee.image

import android.content.Context
import android.util.LruCache
import androidx.test.core.app.ApplicationProvider
import com.mav.marquee.offline.OfflineApplication
import com.mav.marquee.offline.OfflineServer
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Which baked heroes stay on disk. Real bakes against the in-process fixture server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = OfflineApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HeroArtDiskTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val directory = File(context.cacheDir, "hero-art-v3")
    private lateinit var server: OfflineServer

    @Before fun setup() { server = OfflineServer(context); server.start() }
    @After fun cleanup() { server.close() }

    private fun hero(name: String) = "${server.url}/Items/$name/Images/Backdrop/0?fillWidth=1280&fillHeight=720"
    private fun contextArt(name: String) = "${server.url}/Items/$name/Images/Backdrop/0?fillWidth=640&fillHeight=360"
    private fun saved(url: String) = File(directory, imageKey(url) + ".jpg")
    private fun savedContext(url: String) = File(directory, imageKey("$url#context-v1") + ".ctx.jpg")
    private fun await(message: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000
        while (!condition()) {
            Assert.assertTrue(message, System.nanoTime() < deadline)
            Thread.sleep(10)
        }
    }
    private fun bake(url: String) {
        runBlocking { Assert.assertNotNull(HeroArt.load(url)) }
        await("A finished bake is written to disk") { saved(url).exists() }
    }

    @Test fun startupHeroSurvivesTenNewerBakes() {
        val startup = hero("startup")
        HeroArt.prefetch(startup)
        await("The startup hero is baked") { saved(startup).exists() && File(directory, "startup").exists() }
        saved(startup).setLastModified(1_000)
        HeroArt.init(context) // A new process knows the pin only from disk.
        val newer = List(10) { hero("newer-$it") }
        newer.forEach(::bake)
        await("Disk use stays bounded") { directory.listFiles()!!.count { it.extension == "jpg" } <= 9 }
        Assert.assertTrue("Newer artwork must not delete the next cold start's hero", saved(startup).exists())
        Assert.assertFalse("The oldest unpinned hero is dropped", saved(newer.first()).exists())
        Assert.assertTrue(saved(newer.last()).exists())
    }

    @Test fun contextArtDoesNotPushOutHeroes() {
        val hero = hero("hero")
        bake(hero)
        saved(hero).setLastModified(1_000)
        repeat(10) { i ->
            val url = contextArt("context-$i")
            runBlocking { Assert.assertNotNull(HeroArt.load(url, context = true)) }
            await("Context art is written to disk") { savedContext(url).exists() }
        }
        Assert.assertTrue(saved(hero).exists())
    }

    @Test fun readingAHeroFromDiskRefreshesItsAge() {
        val first = hero("first")
        bake(first)
        saved(first).setLastModified(1_000)
        val memory = HeroArt::class.java.getDeclaredField("cache").apply { isAccessible = true }.get(HeroArt) as LruCache<*, *>
        memory.evictAll()
        runBlocking { Assert.assertNotNull(HeroArt.load(first)) }
        Assert.assertTrue(saved(first).lastModified() > 1_000)
    }

    @Test fun contextArtKeepsOnlyItsBakedCopyInMemory() {
        val url = contextArt("dwell")
        runBlocking { Assert.assertNotNull(HeroArt.load(url, context = true)) }
        Assert.assertNotNull(HeroArt.cached(url, context = true))
        Assert.assertNull("The raw backdrop must not take poster memory", MarqueeImages.cached(url))
    }
}
