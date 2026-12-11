package com.cruyfford.discplayer

import android.content.Context

/** App-wide settings (Settings screen). Player look/sound options live in the "player" preferences. */
object AppPrefs {
    private fun p(c: Context) = c.getSharedPreferences("player", 0)

    /** Subtitle language picked by default: "العربية", "الإنجليزية" or "إيقاف". */
    fun defaultSubs(c: Context) = p(c).getString("def_sub", "العربية") ?: "العربية"
    /** Audio language picked by default: "العربية" or "الأصلية". */
    fun defaultAudio(c: Context) = p(c).getString("def_audio", "العربية") ?: "العربية"
    /** Continue where the film was stopped when pressing Play. */
    fun autoResume(c: Context) = p(c).getBoolean("auto_resume", false)
    fun autoNext(c: Context) = p(c).getBoolean("auto_next", true)
    fun skipIntro(c: Context) = p(c).getBoolean("skip_intro", true)
    /** Minutes without a key press before the screensaver, 0 = off. */
    fun saverMinutes(c: Context) = p(c).getInt("saver_min", 3)
    /** Seek step of the left/right keys in seconds. */
    fun seekStep(c: Context) = p(c).getInt("seek_step", 10)
}
