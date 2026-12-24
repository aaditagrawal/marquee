package com.mav.marquee

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.mav.marquee.data.Session
import com.mav.marquee.data.ImageUrls
import com.mav.marquee.image.MarqueeImages
import com.mav.marquee.ui.home.HomeController
import com.mav.marquee.ui.home.HomePerf
import com.mav.marquee.ui.components.CardCaptionLayouts

class MarqueeApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        HomePerf.stage("application")
        Session.init(this)
        // Low-priority background probe; cached for the first PlaybackInfo request.
        com.mav.marquee.player.PlaybackCapabilities.warm(this)
        CardCaptionLayouts.init(this)
        com.mav.marquee.ui.home.ContextTextLayouts.init(this)
        com.mav.marquee.ui.home.HeroTextLayouts.init(this)
        ImageUrls.init(this)
        MarqueeImages.init(this)
        HomePerf.stage("session-ready")
        // Start reading the Home snapshot + the network refresh before the Activity is even created.
        HomeController.preload(this)
        registerActivityLifecycleCallbacks(playerWatcher)
    }

    /**
     * The only other activity is the player. It sends its final progress in onStop, before this callback and
     * after MainActivity has resumed, so onStop is the moment Continue Watching becomes worth asking for.
     */
    private val playerWatcher = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) { if (activity !is MainActivity) HomeController.playbackStarted() }
        override fun onActivityStopped(activity: Activity) { if (activity !is MainActivity) HomeController.playbackStopped(this@MarqueeApplication) }
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        MarqueeImages.trim(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            CardCaptionLayouts.trim()
            com.mav.marquee.ui.home.ContextTextLayouts.trim()
            com.mav.marquee.ui.home.HeroTextLayouts.trim()
        }
    }
}
