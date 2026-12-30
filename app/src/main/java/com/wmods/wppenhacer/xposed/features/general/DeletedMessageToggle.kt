package com.wmods.wppenhacer.xposed.features.general

import android.content.SharedPreferences
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.edit
import androidx.core.view.children
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
import com.wmods.wppenhacer.xposed.features.listeners.ConversationItemListener
import com.wmods.wppenhacer.xposed.features.providers.ContextMenuActionProvider
import com.wmods.wppenhacer.xposed.utils.DesignUtils
import com.wmods.wppenhacer.xposed.utils.Utils
import java.util.concurrent.ConcurrentHashMap

/**
 * Lets the user show a message kept by [AntiRevoke] as deleted, and bring it back. Only the chat
 * row changes: the stored message is never modified, so restoring can't lose content.
 */
class DeletedMessageToggle(classLoader: ClassLoader, preferences: SharedPreferences) :
    Feature(classLoader, preferences) {

    companion object {
        private const val KEY_HIDDEN_MESSAGES = "hidden_deleted_messages"

        private val hiddenMessages: MutableSet<String> by lazy {
            ConcurrentHashMap.newKeySet<String>().apply {
                addAll(WppCore.getPrivPrefs().getStringSet(KEY_HIDDEN_MESSAGES, null).orEmpty())
            }
        }

        fun isHidden(messageId: String): Boolean = messageId in hiddenMessages

        private fun setHidden(messageId: String, hidden: Boolean) {
            if (hidden) hiddenMessages.add(messageId) else hiddenMessages.remove(messageId)
            WppCore.getPrivPrefs().edit {
                putStringSet(KEY_HIDDEN_MESSAGES, HashSet(hiddenMessages))
            }
        }
    }

    override fun doHook() {
        ContextMenuActionProvider.register { _, _, fMessage ->
            val messageId = fMessage.key.messageID
            val hidden = isHidden(messageId)
            if (!hidden && !AntiRevoke.isRevoked(fMessage)) return@register null

            ContextMenuActionProvider.ContextMenuAction(
                title = Utils.getString(
                    if (hidden) R.string.restore_message else R.string.show_as_deleted
                )
            ) {
                setHidden(messageId, !hidden)
                ConversationItemListener.notifyDataSetChanged()
            }
        }

        // WhatsApp must always get the row back untouched, or a recycled row would stay hidden.
        Unobfuscator.loadConversationAdapterGetViewMethod(classLoader).hook {
            before { (args[1] as? ViewGroup)?.let(::showContent) }
        }
        ConversationItemListener.addListener { fMessage, row ->
            if (isHidden(fMessage.key.messageID)) hideContent(row)
        }
        runCatching {
            Unobfuscator.loadRefreshConversationMethod(classLoader).hook {
                before { (args[0] as? ViewGroup)?.let(::showContent) }
                after {
                    val row = args[0] as? ViewGroup ?: return@after
                    val messageId = ConversationItemListener.getBoundMessageId(row) ?: return@after
                    if (isHidden(messageId)) hideContent(row)
                }
            }
        }.onFailure { logDebug(it) }
    }

    private fun hideContent(row: ViewGroup) {
        showContent(row)
        val dateView = row.findViewById<TextView>(Utils.getID("date", "id")) ?: return
        val textView = row.findViewById<TextView>(Utils.getID("message_text", "id"))
            ?.takeIf { it.visibility == View.VISIBLE }
        val senderView = row.findViewById<View>(Utils.getID("name_in_group", "id"))

        val visibleViews = listOfNotNull(dateView, textView, senderView)
        val ancestors = visibleViews.flatMapTo(HashSet<View>()) { view ->
            generateSequence(view.parent as? View) { it.parent as? View }.takeWhile { it !== row }
        }
        val undo = ArrayList<() -> Unit>()

        fun hideOthers(group: ViewGroup) {
            for (child in group.children) {
                if (child in visibleViews) continue
                if (child in ancestors) {
                    hideOthers(child as ViewGroup)
                } else if (child.visibility != View.GONE) {
                    val visibility = child.visibility
                    child.visibility = View.GONE
                    undo += { child.visibility = visibility }
                }
            }
        }
        hideOthers(row)

        val label = Utils.getString(R.string.this_message_was_deleted)
        val labelView = textView ?: dateView
        val originalText = labelView.text
        undo += { labelView.text = originalText }
        if (textView != null) {
            textView.text = label
        } else {
            // Media rows have no text view, and draw the date in white over the picture.
            val originalColors = dateView.textColors
            undo += { dateView.setTextColor(originalColors) }
            dateView.setTextColor(DesignUtils.getPrimaryTextColor())
            dateView.text = "$label | $originalText"
        }
        row.setTag(R.string.show_as_deleted, undo)
    }

    private fun showContent(row: ViewGroup) {
        val undo = row.getTag(R.string.show_as_deleted) as? List<*> ?: return
        row.setTag(R.string.show_as_deleted, null)
        @Suppress("UNCHECKED_CAST")
        (undo as List<() -> Unit>).forEach { it() }
    }

    override fun getPluginName(): String = "Deleted Message Toggle"
}
