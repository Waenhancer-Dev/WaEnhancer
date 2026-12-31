package com.wmods.wppenhacer.xposed.features.general

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.view.Menu
import android.widget.Toast
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.core.components.FMessageWpp
import com.wmods.wppenhacer.xposed.core.db.DelMessageStore
import com.wmods.wppenhacer.xposed.core.db.MessageStore
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
import com.wmods.wppenhacer.xposed.utils.Utils

/**
 * Adds an item to "More" in the chat menu that shows the messages of that chat kept by [AntiRevoke].
 * They are opened in WhatsApp's starred messages screen, so WhatsApp draws them as in the chat and
 * handles the taps, the media and the selection.
 */
class DeletedMessagesList(classLoader: ClassLoader, preferences: SharedPreferences) :
    Feature(classLoader, preferences) {

    private companion object {
        const val EXTRA_DELETED_MESSAGES = "wae_deleted_messages"
        const val EXTRA_JID = "jid"

        // The id WhatsApp gives to "More" in the chat menu.
        const val MORE_SUBMENU_ID = 1
    }

    // Only used on the main thread.
    private var showingDeletedMessages = false

    override fun doHook() {
        val setMessagesMethod = Unobfuscator.loadStarredMessagesSetListMethod(classLoader)
        val screenClass = Unobfuscator.loadStarredMessagesActivityClass(classLoader)

        screenClass.getDeclaredMethod("onCreate", Bundle::class.java).hook {
            after {
                val activity = instance as Activity
                if (isDeletedMessagesScreen(activity)) {
                    activity.title = Utils.getString(R.string.deleted_message_notification_channel)
                }
            }
        }
        // Its items search and unstar the starred messages, not the ones shown here.
        screenClass.getDeclaredMethod("onCreateOptionsMenu", Menu::class.java).hook {
            before { if (isDeletedMessagesScreen(instance as Activity)) result = true }
        }
        // WhatsApp calls it with the starred messages each time it loads them.
        setMessagesMethod.hook {
            before {
                val activity = args[0] as Activity
                if (showingDeletedMessages || !isDeletedMessagesScreen(activity)) return@before
                result = null
                loadDeletedMessages(activity) { messages ->
                    showingDeletedMessages = true
                    try {
                        setMessagesMethod.invoke(null, activity, messages)
                    } finally {
                        showingDeletedMessages = false
                    }
                }
            }
        }

        Unobfuscator.loadOnCreatedMenuConversation(classLoader).hook {
            after {
                val menu = args[0] as Menu
                val itemId = R.string.deleted_message_notification_channel
                if (menu.findItem(itemId) != null) return@after
                // Not every chat has the "More" submenu.
                val targetMenu = menu.findItem(MORE_SUBMENU_ID)?.subMenu ?: menu
                targetMenu.add(0, itemId, 0, itemId).setOnMenuItemClickListener {
                    openDeletedMessages(screenClass)
                    true
                }
            }
        }
    }

    private fun isDeletedMessagesScreen(activity: Activity): Boolean =
        activity.intent?.getBooleanExtra(EXTRA_DELETED_MESSAGES, false) == true

    private fun openDeletedMessages(screenClass: Class<*>) {
        val activity = WppCore.getCurrentActivity() ?: return
        val chatJid = WppCore.getCurrentUserJid()?.takeUnless { it.isNull } ?: return
        val intent = Intent(activity, screenClass)
            .putExtra(EXTRA_JID, chatJid.userRawString ?: chatJid.phoneRawString ?: return)
            .putExtra(EXTRA_DELETED_MESSAGES, true)

        Utils.databaseExecutor.execute {
            val isEmpty = getDeletedRowIds(chatJid).isEmpty()
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (isEmpty) {
                    Utils.showToast(
                        Utils.getString(R.string.no_deleted_messages),
                        Toast.LENGTH_SHORT
                    )
                } else {
                    activity.startActivity(intent)
                }
            }
        }
    }

    private fun loadDeletedMessages(activity: Activity, onLoaded: (List<Any>) -> Unit) {
        val chatJid = FMessageWpp.UserJid(activity.intent.getStringExtra(EXTRA_JID))
        Utils.databaseExecutor.execute {
            val messages = getDeletedRowIds(chatJid).mapNotNull(WppCore::getFMessageFromRowId)
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) onLoaded(messages)
            }
        }
    }

    private fun getDeletedRowIds(chatJid: FMessageWpp.UserJid): List<Long> =
        MessageStore.getInstance().getRowIdsByKeys(
            DelMessageStore.getInstance(Utils.application)
                .getMessagesByChat(chatJid.lidRawString, chatJid.pnRawString)
        )

    override fun getPluginName(): String = "Deleted Messages List"
}
