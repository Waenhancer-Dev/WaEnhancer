package com.wmods.wppenhacer.xposed.features.general

import android.content.SharedPreferences
import android.view.Menu
import androidx.core.content.edit
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.core.components.FMessageWpp
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
import com.wmods.wppenhacer.xposed.features.listeners.ConversationItemListener
import com.wmods.wppenhacer.xposed.utils.ReflectionUtils
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * Lets the user show a message kept by [AntiRevoke] as deleted, and bring it back, from the menu of
 * the selected messages. The chat gets WhatsApp's own revoked version of the message, so WhatsApp
 * draws its own deleted row. The stored message is never modified, so restoring can't lose content.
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

    private val converted = ConcurrentHashMap<String, Any>()

    private val keyField by lazy { Unobfuscator.loadMessageKeyField(classLoader) }

    private val revokedConstructor by lazy {
        Unobfuscator.loadRevokedFMessageConstructor(classLoader)
    }

    // Row id and sort id: the constructor leaves them unset, the chat list needs them.
    private val idFields by lazy {
        FMessageWpp.TYPE.declaredFields.filter {
            it.type == Long::class.javaPrimitiveType && Modifier.isVolatile(it.modifiers)
        }.onEach { it.isAccessible = true }
    }

    override fun doHook() {
        // Resolve everything first: with a hook missing, a hidden message couldn't be restored.
        revokedConstructor.isAccessible = true
        val getItemMethod = Unobfuscator.loadConversationAdapterGetItemMethod(classLoader)
        val refreshMethod = Unobfuscator.loadRefreshConversationMethod(classLoader)
        val menuMethods = Unobfuscator.loadMessageSelectionMenuMethods(classLoader)

        hookSelectionMenu(menuMethods)
        getItemMethod.hook {
            after { result = result?.let(::toRevokedIfHidden) }
        }
        refreshMethod.hook {
            before { args[1] = args[1]?.let(::toRevokedIfHidden) }
        }
    }

    private fun hookSelectionMenu(menuMethods: Array<Method>) {
        val menuClass = menuMethods.first().declaringClass
        val selectedMessagesMethods = menuClass.declaredMethods.filter {
            it.parameterCount == 0 && it.returnType == Collection::class.java
        }
        // Called by WhatsApp after each action to end the selection.
        val endSelectionMethod = menuClass.interfaces.flatMap { it.methods.toList() }.single {
            it.parameterCount == 0 && it.returnType == Void.TYPE
        }

        menuMethods.forEach { menuMethod ->
            menuMethod.hook {
                // WhatsApp hides the items it doesn't know, so add it again every time.
                before { (args[0] as Menu).removeItem(R.string.show_as_deleted) }
                after {
                    val callback = instance
                    val messages = selectedMessagesMethods
                        .flatMap { it.invoke(callback) as? Collection<*> ?: emptyList<Any>() }
                        .filterNotNull()
                    if (messages.isEmpty()) return@after

                    val messageIds = messages.map(::getMessageId)
                    val hidden = messageIds.all(::isHidden)
                    if (!hidden && !messages.all { AntiRevoke.isRevoked(FMessageWpp(it)) }) {
                        return@after
                    }

                    (args[0] as Menu).add(
                        0,
                        R.string.show_as_deleted,
                        0,
                        if (hidden) R.string.restore_message else R.string.show_as_deleted
                    ).setOnMenuItemClickListener {
                        messageIds.forEach { id ->
                            setHidden(id, !hidden)
                            converted.remove(id)
                        }
                        endSelectionMethod.invoke(callback)
                        ConversationItemListener.notifyDataSetChanged()
                        true
                    }
                }
            }
        }
    }

    private fun getMessageId(message: Any): String =
        ReflectionUtils.getObjectField(keyField.get(message), "A01") as String

    private fun toRevokedIfHidden(message: Any): Any {
        if (hiddenMessages.isEmpty() || revokedConstructor.declaringClass.isInstance(message)) {
            return message
        }
        val messageId = getMessageId(message)
        if (!isHidden(messageId)) return message

        // The chat compares messages by identity, so always return the same instance.
        return converted.getOrPut(messageId) {
            runCatching {
                revokedConstructor.newInstance(
                    message, keyField.get(message), FMessageWpp(message).timeStamp
                ).also { copy -> idFields.forEach { it.setLong(copy, it.getLong(message)) } }
            }.getOrElse {
                logDebug(it)
                return message
            }
        }
    }

    override fun getPluginName(): String = "Deleted Message Toggle"
}
