package dev.trechos

/**
 * Emojis do painel, por categoria. O ícone da categoria é o próprio primeiro emoji dela.
 * Lista fixa e curta de propósito (os mais usados): cabe no app sem baixar nada.
 */
object Emojis {
    class Category(val name: String, val icon: String, val items: List<String>)

    private fun list(s: String) = s.trim().split(Regex("\\s+"))

    val CATEGORIES = listOf(
        Category("Rostos", "😀", list("""
            😀 😃 😄 😁 😆 😅 🤣 😂 🙂 🙃 😉 😊 😇 🥰 😍 🤩 😘 😗 😚 😙 😋 😛 😜 🤪 😝 🤑 🤗 🤭
            🤫 🤔 🤐 🤨 😐 😑 😶 😏 😒 🙄 😬 😮‍💨 🤥 😌 😔 😪 🤤 😴 😷 🤒 🤕 🤢 🤮 🥵 🥶 🥴 😵 🤯
            🤠 🥳 😎 🤓 🧐 😕 😟 🙁 😮 😯 😲 😳 🥺 🥹 😦 😧 😨 😰 😥 😢 😭 😱 😖 😣 😞 😓 😩 😫
            🥱 😤 😡 😠 🤬 😈 👿 💀 💩 🤡 👻 👽 🤖 😺 😸 😹 😻 😼 😽 🙀 😿 😾 🙈 🙉 🙊
        """)),
        Category("Gestos", "👍", list("""
            👍 👎 👌 🤌 🤏 ✌️ 🤞 🫰 🤟 🤘 🤙 👈 👉 👆 👇 ☝️ 👋 🤚 🖐️ ✋ 🖖 🫶 👏 🙌 👐 🤲 🤝 🙏
            ✍️ 💪 🦾 🫡 🤷 🤦 🙋 🙇 💁 🙆 🙅 🧏 👀 👁️ 🧠 🫀 👂 👃 👄 💋 👶 🧒 👦 👧 🧑 👨 👩 🧓
            👴 👵 👮 🧑‍💻 🧑‍🍳 🧑‍🎓 🧑‍🏫 🧑‍⚕️ 🏃 🚶 💃 🕺 👯 🧘 🛌 👪 💑 💏
        """)),
        Category("Corações", "❤️", list("""
            ❤️ 🧡 💛 💚 💙 💜 🖤 🤍 🤎 🩷 🩵 🩶 💔 ❤️‍🔥 ❤️‍🩹 ❣️ 💕 💞 💓 💗 💖 💘 💝 💟 ♥️ 💌 💯
            💢 💥 💫 💦 💨 🕳️ 💬 🗨️ 💭 💤 ✨ ⭐ 🌟 🔥 🎉 🎊
        """)),
        Category("Natureza", "🐶", list("""
            🐶 🐱 🐭 🐹 🐰 🦊 🐻 🐼 🐨 🐯 🦁 🐮 🐷 🐸 🐵 🐔 🐧 🐦 🐤 🦆 🦅 🦉 🐺 🐴 🦄 🐝 🐛 🦋
            🐌 🐞 🐢 🐍 🦎 🐙 🦑 🦀 🐠 🐟 🐬 🐳 🦈 🐊 🐘 🦒 🐄 🐖 🐑 🐐 🐕 🐈 🐓 🦜 🌸 🌹 🌻 🌼
            🌷 🌱 🌲 🌳 🌴 🌵 🍀 🍁 🍂 🍃 🌍 🌙 ☀️ ⛅ ☁️ 🌧️ ⛈️ ❄️ ☃️ 🌈 🌊 ☔
        """)),
        Category("Comida", "🍕", list("""
            🍎 🍐 🍊 🍋 🍌 🍉 🍇 🍓 🫐 🍒 🍑 🥭 🍍 🥥 🥝 🍅 🥑 🥦 🥕 🌽 🌶️ 🥔 🧄 🧅 🍞 🧀 🥚 🍳
            🥓 🥩 🍗 🍖 🌭 🍔 🍟 🍕 🥪 🌮 🌯 🥗 🍝 🍜 🍲 🍣 🍱 🍤 🍙 🍚 🍰 🎂 🧁 🍩 🍪 🍫 🍬 🍭
            🍦 🍿 ☕ 🍵 🧃 🥤 🧋 🍺 🍻 🥂 🍷 🍸 🍹 🧉 🥛
        """)),
        Category("Atividades", "⚽", list("""
            ⚽ 🏀 🏈 ⚾ 🎾 🏐 🏉 🎱 🏓 🏸 🥊 🥋 ⛳ 🎣 🎽 🛹 🚴 🏊 🏄 🧗 🏋️ 🏆 🥇 🥈 🥉 🏅 🎮 🕹️
            🎲 🧩 ♟️ 🎯 🎳 🎤 🎧 🎸 🎹 🥁 🎺 🎻 🎬 🎨 📷 📸 🎁 🎈 🎄 🎃
        """)),
        Category("Viagem", "🚗", list("""
            🚗 🚕 🚙 🚌 🏎️ 🚓 🚑 🚒 🛻 🚚 🏍️ 🛵 🚲 🛴 🚂 🚆 🚇 ✈️ 🛫 🛬 🚀 🛸 🚁 ⛵ 🚤 🛳️ ⚓ 🗺️
            🏠 🏡 🏢 🏫 🏥 🏦 🏨 ⛪ 🏰 🗽 🗼 🏖️ 🏝️ ⛰️ 🏔️ 🌋 🏕️ 🌃 🌆 🌅 🎡 🎢
        """)),
        Category("Objetos", "💡", list("""
            📱 💻 ⌨️ 🖥️ 🖨️ 🖱️ 💾 💿 📀 🎥 📺 📻 ⏰ ⌚ ⏳ 🔋 🔌 💡 🔦 🕯️ 💸 💵 💰 💳 💎 🔧 🔨 🛠️
            ⚙️ 🧰 🔑 🗝️ 🔒 🔓 🚪 🛏️ 🛋️ 🚿 🛁 🧴 🧹 🛒 🎒 👓 🕶️ 👕 👖 👗 👟 👠 🧢 👑 💍 📚 📖 ✏️
            🖊️ 📝 📌 📎 ✂️ 📅 📆 📊 📈 📉 📦 ✉️ 📧 📞 ☎️ 💊 💉 🩺
        """)),
        Category("Símbolos", "✅", list("""
            ✅ ☑️ ✔️ ❌ ❎ ➕ ➖ ✖️ ➗ ❓ ❔ ❗ ❕ ‼️ ⁉️ ⚠️ 🚫 ⛔ 🔴 🟠 🟡 🟢 🔵 🟣 ⚫ ⚪ 🟥 🟩
            🟦 ⬛ ⬜ 🔶 🔷 🔺 🔻 ▶️ ⏸️ ⏹️ ⏺️ ⏭️ ⏮️ 🔁 🔀 🔄 ⬆️ ⬇️ ⬅️ ➡️ ↩️ ↪️ 🆗 🆕 🆒 🆓 🔝 🔜
            ♻️ ⚡ 💲 ©️ ®️ ™️ #️⃣ 🔢 🎵 🎶 💤 🏳️ 🏴 🏁 🚩 🏳️‍🌈 🇧🇷 🇵🇹 🇺🇸 🇪🇸
        """)),
    )
}
