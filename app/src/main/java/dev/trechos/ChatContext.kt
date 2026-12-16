package dev.trechos

/**
 * Últimas mensagens RECEBIDAS em cada conversa, lidas das notificações dos apps de mensagem
 * ([NotificationReader]). É o "contexto" da resposta: o que a outra pessoa disse.
 *
 * Fica só na memória do processo do teclado: nunca é salvo em disco nem enviado.
 * Cada conversa é esquecida [TTL_MS] depois da última mensagem.
 */
object ChatContext {
    class Message(val sender: String, val text: String, val at: Long)
    class Conversation(val pkg: String, val title: String, val messages: List<Message>, val at: Long)

    const val TTL_MS = 30L * 60 * 1000
    private const val MAX_MESSAGES = 8
    private const val MAX_CONVERSATIONS = 20

    private val conversations = LinkedHashMap<String, Conversation>()

    /** Apps de mensagem que podem ser lidos (o usuário escolhe quais nas configurações). */
    val APPS = linkedMapOf(
        "com.whatsapp" to "WhatsApp",
        "com.whatsapp.w4b" to "WhatsApp Business",
        "org.telegram.messenger" to "Telegram",
        "com.instagram.android" to "Instagram",
        "com.google.android.apps.messaging" to "Mensagens",
        "org.thoughtcrime.securesms" to "Signal",
    )
    val DEFAULT_APPS = setOf("com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger", "com.instagram.android")

    @Synchronized
    fun put(pkg: String, title: String, messages: List<Message>) {
        if (messages.isEmpty()) return
        val key = "$pkg|$title"
        val old = conversations.remove(key)
        // junta com o que já havia (notificações novas às vezes trazem só a última mensagem)
        val merged = ((old?.messages ?: emptyList()) + messages)
            .distinctBy { "${it.sender}|${it.text}|${it.at / 1000}" }
            .sortedBy { it.at }
            .takeLast(MAX_MESSAGES)
        conversations[key] = Conversation(pkg, title, merged, merged.last().at)
        while (conversations.size > MAX_CONVERSATIONS) conversations.remove(conversations.keys.first())
        prune()
    }

    /** A conversa mais recente do app [pkg] (onde você provavelmente está respondendo). */
    @Synchronized
    fun latest(pkg: String?, now: Long = System.currentTimeMillis()): Conversation? {
        prune(now)
        if (pkg == null) return null
        return conversations.values.filter { it.pkg == pkg }.maxByOrNull { it.at }
    }

    /** A conversa mais recente de qualquer app (para mostrar nas configurações que está funcionando). */
    @Synchronized
    fun newest(now: Long = System.currentTimeMillis()): Conversation? {
        prune(now)
        return conversations.values.maxByOrNull { it.at }
    }

    @Synchronized
    fun clear() = conversations.clear()

    private fun prune(now: Long = System.currentTimeMillis()) {
        conversations.entries.removeAll { now - it.value.at > TTL_MS }
    }
}
