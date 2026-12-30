package com.wmods.wppenhacer.preference

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.utils.EmojiFontConfig
import com.wmods.wppenhacer.utils.EmojiFontManager
import com.wmods.wppenhacer.utils.EmojiFontValidator
import com.wmods.wppenhacer.utils.FilePicker
import java.util.concurrent.Executors

class EmojiFontPreference(context: Context, attrs: AttributeSet?) : Preference(context, attrs),
    FilePicker.OnUriPickedListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "WAE-EmojiFontUI").apply { isDaemon = true }
    }

    private var activeDialog: AlertDialog? = null
    private var dialogViews: DialogViews? = null
    private var downloadController: EmojiFontManager.DownloadController? = null
    private var busy = false
    private var updatingUi = false

    private class DialogViews(root: View) {
        val previewSamples: TextView = root.findViewById(R.id.emoji_preview_samples)
        val previewStatus: TextView = root.findViewById(R.id.emoji_preview_status)
        val radioGroup: RadioGroup = root.findViewById(R.id.emoji_font_radio_group)
        val radioDefault: RadioButton = root.findViewById(R.id.radio_emoji_default)
        val radioIos: RadioButton = root.findViewById(R.id.radio_emoji_ios)
        val radioCustom: RadioButton = root.findViewById(R.id.radio_emoji_custom)
        val iosStatusText: TextView = root.findViewById(R.id.ios_font_status_text)
        val customStatusText: TextView = root.findViewById(R.id.custom_font_status_text)
        val progressContainer: LinearLayout = root.findViewById(R.id.emoji_progress_container)
        val progressIndicator: LinearProgressIndicator = root.findViewById(R.id.emoji_download_progress)
        val progressStatusText: TextView = root.findViewById(R.id.emoji_download_status_text)
        val cancelButton: MaterialButton = root.findViewById(R.id.btn_cancel_download)
        val downloadIosButton: MaterialButton = root.findViewById(R.id.btn_download_ios)
        val importTtfButton: MaterialButton = root.findViewById(R.id.btn_import_ttf)
        val deleteFontButton: MaterialButton = root.findViewById(R.id.btn_delete_font)
    }

    init {
        isPersistent = false
        refreshSummary()
    }

    override fun onAttached() {
        super.onAttached()
        refreshSummary()
    }

    override fun onClick() {
        super.onClick()
        showEmojiFontDialog()
    }

    fun refreshSummary() {
        val mode = EmojiFontManager.getActiveMode(context)
        val iosStatus = EmojiFontManager.getIosFontStatus(context)
        val customStatus = EmojiFontManager.getCustomFontStatus(context)

        summary = when (mode) {
            EmojiFontConfig.Mode.DEFAULT -> context.getString(R.string.emoji_font_sum)
            EmojiFontConfig.Mode.IOS -> if (iosStatus.exists) {
                context.getString(
                    R.string.emoji_font_summary_ios_active,
                    EmojiFontConfig.IOS_FONT_VERSION
                )
            } else {
                context.getString(R.string.emoji_font_ios_not_downloaded)
            }

            EmojiFontConfig.Mode.CUSTOM -> if (customStatus.exists) {
                context.getString(
                    R.string.emoji_font_summary_custom_active,
                    customStatus.displayName ?: "custom_emoji.ttf"
                )
            } else {
                context.getString(R.string.emoji_font_custom_not_selected)
            }
        }
    }

    private fun showEmojiFontDialog() {
        val dialogView = LayoutInflater.from(context).inflate(R.layout.dialog_emoji_font, null)
        val views = DialogViews(dialogView)
        dialogViews = views

        views.previewSamples.text = EmojiFontConfig.PREVIEW_SAMPLE_EMOJIS

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.emoji_font)
            .setView(dialogView)
            .setPositiveButton(android.R.string.ok, null)
            .create()

        activeDialog = dialog

        views.radioGroup.setOnCheckedChangeListener { _, checkedId ->
            if (updatingUi || busy) return@setOnCheckedChangeListener
            when (checkedId) {
                R.id.radio_emoji_default -> {
                    EmojiFontManager.setMode(context, EmojiFontConfig.Mode.DEFAULT)
                    refreshDialogUi()
                }

                R.id.radio_emoji_ios -> {
                    if (EmojiFontManager.getIosFontStatus(context).exists) {
                        EmojiFontManager.setMode(context, EmojiFontConfig.Mode.IOS)
                        refreshDialogUi()
                    } else {
                        startIosDownload()
                    }
                }

                R.id.radio_emoji_custom -> {
                    if (EmojiFontManager.getCustomFontStatus(context).exists) {
                        EmojiFontManager.setMode(context, EmojiFontConfig.Mode.CUSTOM)
                        refreshDialogUi()
                    } else {
                        launchCustomFontPicker()
                        refreshDialogUi()
                    }
                }
            }
        }

        views.downloadIosButton.setOnClickListener {
            if (!busy) startIosDownload()
        }

        views.importTtfButton.setOnClickListener {
            if (!busy) launchCustomFontPicker()
        }

        views.deleteFontButton.setOnClickListener {
            if (!busy) confirmDeleteDownloadedFonts()
        }

        views.cancelButton.setOnClickListener {
            downloadController?.cancel()
        }

        dialog.setOnDismissListener {
            downloadController?.cancel()
            downloadController = null
            busy = false
            activeDialog = null
            dialogViews = null
            refreshSummary()
        }

        refreshDialogUi()
        dialog.show()
    }

    private fun refreshDialogUi() {
        refreshSummary()
        val views = dialogViews ?: return

        val mode = EmojiFontManager.getActiveMode(context)
        val iosStatus = EmojiFontManager.getIosFontStatus(context)
        val customStatus = EmojiFontManager.getCustomFontStatus(context)

        updatingUi = true
        try {
            views.radioDefault.isChecked = mode == EmojiFontConfig.Mode.DEFAULT
            views.radioIos.isChecked = mode == EmojiFontConfig.Mode.IOS && iosStatus.exists
            views.radioCustom.isChecked = mode == EmojiFontConfig.Mode.CUSTOM && customStatus.exists
            if (mode == EmojiFontConfig.Mode.IOS && !iosStatus.exists) {
                views.radioDefault.isChecked = true
            } else if (mode == EmojiFontConfig.Mode.CUSTOM && !customStatus.exists) {
                views.radioDefault.isChecked = true
            }
        } finally {
            updatingUi = false
        }

        views.iosStatusText.text = if (iosStatus.exists) {
            context.getString(
                R.string.emoji_font_ios_downloaded_status,
                EmojiFontConfig.IOS_FONT_VERSION,
                EmojiFontConfig.formatFileSize(iosStatus.fileSize)
            )
        } else {
            context.getString(R.string.emoji_font_ios_not_downloaded)
        }

        views.customStatusText.text = if (customStatus.exists) {
            context.getString(
                R.string.emoji_font_custom_selected_status,
                customStatus.displayName ?: customStatus.file.name,
                EmojiFontConfig.formatFileSize(customStatus.fileSize)
            )
        } else {
            context.getString(R.string.emoji_font_custom_not_selected)
        }

        views.downloadIosButton.setText(
            if (iosStatus.exists) R.string.emoji_font_redownload_ios
            else R.string.emoji_font_download_ios
        )

        val hasAnyStoredFont = iosStatus.exists || customStatus.exists
        views.deleteFontButton.visibility = if (hasAnyStoredFont) View.VISIBLE else View.GONE

        val activeFile = EmojiFontManager.getActiveFontFile(context)
        val previewTypeface = EmojiFontManager.loadPreviewTypeface(activeFile)
        views.previewSamples.typeface = previewTypeface ?: Typeface.DEFAULT
        views.previewStatus.text = when {
            mode == EmojiFontConfig.Mode.IOS && previewTypeface != null ->
                context.getString(R.string.emoji_font_summary_ios_active, EmojiFontConfig.IOS_FONT_VERSION)

            mode == EmojiFontConfig.Mode.CUSTOM && previewTypeface != null ->
                context.getString(
                    R.string.emoji_font_summary_custom_active,
                    customStatus.displayName ?: customStatus.file.name
                )

            else -> context.getString(R.string.emoji_font_mode_default)
        }

        setBusyUi(busy)
    }

    private fun setBusyUi(isBusy: Boolean) {
        busy = isBusy
        val views = dialogViews ?: return
        views.progressContainer.visibility = if (isBusy) View.VISIBLE else View.GONE
        views.radioDefault.isEnabled = !isBusy
        views.radioIos.isEnabled = !isBusy
        views.radioCustom.isEnabled = !isBusy
        views.downloadIosButton.isEnabled = !isBusy
        views.importTtfButton.isEnabled = !isBusy
        views.deleteFontButton.isEnabled = !isBusy
        activeDialog?.setCancelable(!isBusy)
        activeDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = !isBusy
    }

    private fun startIosDownload() {
        val views = dialogViews ?: return
        val controller = EmojiFontManager.DownloadController()
        downloadController = controller

        views.progressIndicator.isIndeterminate = true
        views.progressStatusText.setText(R.string.emoji_font_downloading_start)
        views.cancelButton.visibility = View.VISIBLE
        setBusyUi(true)

        val appContext = context.applicationContext
        ioExecutor.execute {
            val result = EmojiFontManager.downloadIosFont(
                context = appContext,
                controller = controller
            ) { downloadedBytes, totalBytes, percent ->
                mainHandler.post {
                    val currentViews = dialogViews ?: return@post
                    if (percent >= 0 && totalBytes > 0L) {
                        currentViews.progressIndicator.isIndeterminate = false
                        currentViews.progressIndicator.setProgressCompat(percent, true)
                        currentViews.progressStatusText.text = context.getString(
                            R.string.emoji_font_downloading_progress,
                            percent,
                            EmojiFontConfig.formatFileSize(downloadedBytes),
                            EmojiFontConfig.formatFileSize(totalBytes)
                        )
                    } else {
                        currentViews.progressIndicator.isIndeterminate = true
                        currentViews.progressStatusText.text = context.getString(
                            R.string.emoji_font_downloading_bytes,
                            EmojiFontConfig.formatFileSize(downloadedBytes)
                        )
                    }
                }
            }

            mainHandler.post {
                downloadController = null
                setBusyUi(false)
                handleOperationResult(result, isIosDownload = true)
            }
        }
    }

    private fun launchCustomFontPicker() {
        FilePicker.setOnUriPickedListener(this)
        FilePicker.fileCapture.launch(
            arrayOf(
                "font/ttf",
                "font/otf",
                "application/x-font-ttf",
                "application/octet-stream",
                "*/*"
            )
        )
    }

    override fun onUriPicked(uri: Uri) {
        val views = dialogViews
        if (views != null) {
            views.progressIndicator.isIndeterminate = true
            views.progressStatusText.setText(R.string.emoji_font_importing)
            views.cancelButton.visibility = View.GONE
            setBusyUi(true)
        }

        val appContext = context.applicationContext
        ioExecutor.execute {
            val result = EmojiFontManager.importCustomFont(appContext, uri)
            mainHandler.post {
                setBusyUi(false)
                handleOperationResult(result, isIosDownload = false)
            }
        }
    }

    private fun handleOperationResult(
        result: EmojiFontManager.OperationResult,
        isIosDownload: Boolean
    ) {
        when (result) {
            is EmojiFontManager.OperationResult.Success -> {
                refreshDialogUi()
                val messageRes = if (isIosDownload) {
                    R.string.emoji_font_ios_download_success
                } else {
                    R.string.emoji_font_custom_import_success
                }
                Toast.makeText(context, messageRes, Toast.LENGTH_SHORT).show()
                if (result.colorFormat == EmojiFontValidator.ColorFormat.SBIX) {
                    Toast.makeText(
                        context,
                        R.string.emoji_font_sbix_warning,
                        Toast.LENGTH_LONG
                    ).show()
                }
            }

            is EmojiFontManager.OperationResult.Failure -> {
                refreshDialogUi()
                if (result.errorCode == EmojiFontManager.ErrorCode.CANCELLED) {
                    Toast.makeText(context, R.string.emoji_font_download_cancelled, Toast.LENGTH_SHORT)
                        .show()
                    return
                }
                val errorMessage = formatErrorMessage(result)
                Toast.makeText(context, errorMessage, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun confirmDeleteDownloadedFonts() {
        val iosExists = EmojiFontManager.getIosFontStatus(context).exists
        val customExists = EmojiFontManager.getCustomFontStatus(context).exists
        if (!iosExists && !customExists) return

        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.emoji_font_delete_downloaded)
            .setMessage(R.string.emoji_font_delete_confirm_msg)
            .setPositiveButton(R.string.emoji_font_delete_action) { _, _ ->
                if (iosExists) EmojiFontManager.deleteIosFont(context)
                if (customExists) EmojiFontManager.deleteCustomFont(context)
                refreshDialogUi()
                Toast.makeText(context, R.string.emoji_font_deleted_toast, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun formatErrorMessage(failure: EmojiFontManager.OperationResult.Failure): String {
        val base = when (failure.errorCode) {
            EmojiFontManager.ErrorCode.NETWORK_ERROR ->
                context.getString(R.string.emoji_font_error_network)

            EmojiFontManager.ErrorCode.NOT_COLOR_EMOJI_FONT ->
                context.getString(R.string.emoji_font_error_not_color_emoji)

            EmojiFontManager.ErrorCode.INVALID_FONT_HEADER,
            EmojiFontManager.ErrorCode.FILE_TOO_SMALL ->
                context.getString(R.string.emoji_font_error_invalid_ttf)

            EmojiFontManager.ErrorCode.FILE_TOO_LARGE ->
                context.getString(R.string.emoji_font_error_too_large)

            EmojiFontManager.ErrorCode.TYPEFACE_LOAD_FAILED ->
                context.getString(R.string.emoji_font_error_load_failed)

            EmojiFontManager.ErrorCode.IO_ERROR,
            EmojiFontManager.ErrorCode.CANCELLED ->
                context.getString(R.string.emoji_font_error_io)
        }
        return if (!failure.detail.isNullOrBlank() &&
            failure.errorCode == EmojiFontManager.ErrorCode.NETWORK_ERROR
        ) {
            "$base (${failure.detail})"
        } else {
            base
        }
    }
}
