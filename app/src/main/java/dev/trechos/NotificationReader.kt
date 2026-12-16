package dev.trechos

import android.app.Notification
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Lê as notificações dos apps de mensagem escolhidos e guarda as últimas mensagens de cada
 * conversa em [ChatContext] (só na memória). Assim o teclado sabe a que você está respondendo.
 * Ao contrário de um serviço de acessibilidade, isto não faz os apps de banco bloquearem o uso.
 */
class NotificationReader : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn ?: return
        try { read(n) } catch (t: Throwable) { CrashLog.record(this, t) }
    }

    private fun read(sbn: StatusBarNotification) {
        val prefs = Prefs.of(this)
        if (!prefs.getBoolean(Prefs.CHAT_CONTEXT, true)) return
        val apps = prefs.getStringSet(Prefs.CHAT_APPS, ChatContext.DEFAULT_APPS) ?: ChatContext.DEFAULT_APPS
        if (sbn.packageName !in apps) return
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return   // o resumo repete as conversas
        val extras = n.extras ?: return

        val title = (extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: extras.getCharSequence(Notification.EXTRA_TITLE))?.toString()?.trim().orEmpty()
        if (title.isEmpty()) return

        val messages = ArrayList<ChatContext.Message>()
        val bundles = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (bundles != null) {
            for (b in bundles) {
                val m = b as? Bundle ?: continue
                val text = m.getCharSequence("text")?.toString()?.trim().orEmpty()
                if (text.isEmpty()) continue
                val sender = senderOf(m) ?: title
                messages.add(ChatContext.Message(sender, text, m.getLong("time", sbn.postTime)))
            }
        } else if (n.category == Notification.CATEGORY_MESSAGE) {
            val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) messages.add(ChatContext.Message(title, text, sbn.postTime))
        }
        ChatContext.put(sbn.packageName, title, messages.filter { !looksLikeSystem(it.text) })
    }

    @Suppress("DEPRECATION")
    private fun senderOf(m: Bundle): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val p = m.getParcelable<android.app.Person>("sender_person")
            if (p != null) return p.name?.toString()
        }
        return m.getCharSequence("sender")?.toString()
    }

    /** Avisos do próprio app ("📷 Foto", "Mensagem apagada"...) não são contexto útil. */
    private fun looksLikeSystem(text: String) =
        text.length < 2 || text.startsWith("📷") || text.startsWith("🎤") || text.startsWith("🎥") ||
            text.contains("mensagem apagada", ignoreCase = true) || text.contains("this message was deleted", ignoreCase = true)
}
