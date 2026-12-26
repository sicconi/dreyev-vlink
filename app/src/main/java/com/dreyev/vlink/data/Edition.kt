package com.dreyev.vlink.data

import com.dreyev.vlink.BuildConfig

/**
 * The only differences between the two apps built from this code (see docs/play-store/RELEASE.md):
 * "dreyev VLink" (flavor `play`, public) and "dreyev VLink AA" (flavor `sideload`, internal testers).
 * Everything else is shared, so a feature added in src/main reaches both. The values are set per
 * flavor in app/build.gradle.kts; the Android Auto screens live in app/src/sideload.
 */
object Edition {
    /** Gemini questions and camera watches. Off in the public app: the key would be readable in the download. */
    val gemini = BuildConfig.GEMINI_API_KEY.isNotEmpty()
    /** TwinLiteNet lane model. Its weights are for non-commercial use, so the public app has the simple finder. */
    val laneModel = BuildConfig.LANE_MODEL
    /** "Hey Drive" model trained on one person's voice. */
    val voiceModel = BuildConfig.VOICE_MODEL
}
