package com.wmods.wppenhacer.ui.fragments

import android.content.Intent
import android.os.Bundle
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.activities.CallRecordingSettingsActivity
import com.wmods.wppenhacer.ui.fragments.base.BasePreferenceFragment
import com.wmods.wppenhacer.xposed.features.others.TinyAsrCatalog
import java.util.Locale

class MediaFragment : BasePreferenceFragment() {
    override fun onResume() {
        super.onResume()
        setDisplayHomeAsUpEnabled(false)
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        super.onCreatePreferences(savedInstanceState, rootKey)
        setPreferencesFromResource(R.xml.fragment_media, rootKey)

        findPreference<Preference>("call_recording_settings")?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), CallRecordingSettingsActivity::class.java))
            true
        }
        findPreference<Preference>("video_call_screen_rec")?.isEnabled = false

        setupLocalLanguagesPref()
    }

    // Offline (TinyASR) transcription language picker, built from the model
    // catalog so the user can download and use any supported language. Added in
    // code to avoid a 38-entry static array and to localize the names.
    private fun setupLocalLanguagesPref() {
        val provider = findPreference<Preference>("transcription_provider") ?: return
        val group = provider.parent ?: return
        val named = TinyAsrCatalog.baseCodes().map { code ->
            val name = Locale(code).getDisplayLanguage(Locale.getDefault())
            code to if (name.isNotBlank() && name != code) "$name ($code)" else code
        }.sortedBy { it.second.lowercase(Locale.getDefault()) }

        val pref = MultiSelectListPreference(requireContext()).apply {
            key = "transcription_local_languages"
            title = getString(R.string.transcription_local_languages)
            dialogTitle = title
            entries = named.map { it.second }.toTypedArray()
            entryValues = named.map { it.first }.toTypedArray()
            summaryProvider = Preference.SummaryProvider<MultiSelectListPreference> { p ->
                if (p.values.isEmpty()) getString(R.string.transcription_local_languages_sum)
                else named.filter { it.first in p.values }.joinToString(", ") { it.second }
            }
        }
        // setDependency must run after the preference is attached to the group,
        // otherwise resolving the "audio_transcription" key crashes the screen.
        group.addPreference(pref)
        pref.dependency = "audio_transcription"
    }
}
