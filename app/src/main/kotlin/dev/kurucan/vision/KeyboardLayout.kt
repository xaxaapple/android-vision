package dev.kurucan.vision

/** Keyboard layouts as plain data (no Android classes, so they are unit tested). */
object KeyboardLayout {
    enum class Lang { EN, RU }
    enum class Page { LETTERS, SYMBOLS, MORE }

    sealed class Action {
        data class Type(val text: String) : Action()
        /** Android key code. */
        data class Code(val code: Int) : Action()
        object Shift : Action()
        object Caps : Action()
        object Ctrl : Action()
        object Alt : Action()
        object Language : Action()
        data class Show(val page: Page) : Action()
        object Desk : Action()
        object Close : Action()
    }

    /** [units]: width in key widths. [code]: physical key, used with Ctrl/Alt. */
    class Key(val label: String, val action: Action, val units: Float = 1f, val alt: String? = null, val code: Int = 0)

    // Values of android.view.KeyEvent.KEYCODE_*.
    const val BACKSPACE = 67; const val ENTER = 66; const val TAB = 61; const val ESC = 111; const val DELETE = 112
    const val LEFT = 21; const val RIGHT = 22; const val UP = 19; const val DOWN = 20
    const val HOME = 122; const val END = 123; const val F1 = 131

    private fun type(s: String, units: Float = 1f, alt: String? = null, code: Int = 0) = Key(s, Action.Type(s), units, alt, code)
    private fun letters(s: String) = s.map { c ->
        type(c.toString(), alt = when (c) { 'е' -> "ё"; 'ь' -> "ъ"; else -> null }, code = codeOf(c))
    }

    fun codeOf(c: Char): Int = when (c) {
        in 'a'..'z' -> 29 + (c - 'a')
        in '0'..'9' -> 7 + (c - '0')
        else -> 0
    }

    private val backspace = Key("⌫", Action.Code(BACKSPACE), 1.5f)
    private val enter = Key("⏎", Action.Code(ENTER), 2f)

    /** Phone-like layout for the floating keyboard. */
    fun floating(lang: Lang, page: Page, shift: Boolean): List<List<Key>> {
        fun case(k: List<Key>) = if (!shift) k else k.map {
            Key(it.label.uppercase(), Action.Type(it.label.uppercase()), it.units, it.alt?.uppercase(), it.code)
        }
        val space = type(" ", 4.5f)
        val bottom = listOf(
            Key(if (page == Page.LETTERS) "123" else "ABC", Action.Show(if (page == Page.LETTERS) Page.SYMBOLS else Page.LETTERS), 1.5f),
            Key("🌐", Action.Language), Key(if (lang == Lang.EN) "English" else "Русский", space.action, 4.5f),
            type("."), enter,
        )
        val rows = when (page) {
            Page.LETTERS -> {
                val r = if (lang == Lang.EN) listOf("qwertyuiop", "asdfghjkl", "zxcvbnm") else listOf("йцукенгшщзх", "фывапролджэ", "ячсмитьбю")
                listOf(case(letters(r[0])), case(letters(r[1])), listOf(Key("⇧", Action.Shift, 1.5f)) + case(letters(r[2])) + backspace)
            }
            Page.SYMBOLS -> listOf(
                "1234567890".map { type(it.toString()) },
                listOf("-", "/", ":", ";", "(", ")", if (lang == Lang.RU) "₽" else "$", "&", "@", "\"").map { type(it) },
                listOf(Key("#+=", Action.Show(Page.MORE), 1.5f)) + listOf(".", ",", "?", "!", "'", "№", "—").map { type(it) } + backspace,
            )
            Page.MORE -> listOf(
                listOf("[", "]", "{", "}", "#", "%", "^", "*", "+", "=").map { type(it) },
                listOf("_", "\\", "|", "~", "<", ">", "€", "£", "¥", "•").map { type(it) },
                listOf(Key("123", Action.Show(Page.SYMBOLS), 1.5f)) + listOf("«", "»", "…", "°", "§", "±", "×").map { type(it) } + backspace,
            )
        }
        return rows + listOf(bottom)
    }

    /** Full PC layout for the desk keyboard. */
    fun desk(lang: Lang, shift: Boolean, caps: Boolean): List<List<Key>> {
        val en = lang == Lang.EN
        fun pairs(plain: String, shifted: String, codes: String) = plain.indices.map { i ->
            val c = plain[i]
            val out = when {
                c.isLetter() -> if (shift != caps) c.uppercaseChar() else c
                shift -> shifted[i]
                else -> c
            }
            type(out.toString(), code = codes.getOrNull(i)?.let(::codeOf)?.takeIf { it != 0 } ?: punctuation(codes.getOrNull(i)))
        }
        val numbers = if (en) pairs("`1234567890-=", "~!@#\$%^&*()_+", "`1234567890-=")
        else pairs("ё1234567890-=", "Ё!\"№;%:?*()_+", "`1234567890-=")
        val top = if (en) pairs("qwertyuiop[]\\", "QWERTYUIOP{}|", "qwertyuiop[]\\")
        else pairs("йцукенгшщзхъ\\", "ЙЦУКЕНГШЩЗХЪ/", "qwertyuiop[]\\")
        val home = if (en) pairs("asdfghjkl;'", "ASDFGHJKL:\"", "asdfghjkl;'")
        else pairs("фывапролджэ", "ФЫВАПРОЛДЖЭ", "asdfghjkl;'")
        val low = if (en) pairs("zxcvbnm,./", "ZXCVBNM<>?", "zxcvbnm,./")
        else pairs("ячсмитьбю.", "ЯЧСМИТЬБЮ,", "zxcvbnm,./")
        val functions = listOf(Key("esc", Action.Code(ESC), 1.5f)) + (1..12).map { Key("F$it", Action.Code(F1 + it - 1)) } +
            Key("del", Action.Code(DELETE), 1.5f)
        return listOf(
            functions,
            numbers + Key("⌫", Action.Code(BACKSPACE), 2f),
            listOf(Key("tab", Action.Code(TAB), 1.5f)) + top + Key("home", Action.Code(HOME), 0.5f + 0f),
            listOf(Key("caps", Action.Caps, 1.8f)) + home + Key("enter", Action.Code(ENTER), 2.2f),
            listOf(Key("shift", Action.Shift, 2.3f)) + low + Key("↑", Action.Code(UP)) + Key("shift", Action.Shift, 1.7f),
            listOf(
                Key("ctrl", Action.Ctrl, 1.3f), Key("alt", Action.Alt, 1.3f), Key(if (en) "EN" else "RU", Action.Language, 1.3f),
                Key("", Action.Type(" "), 6f), Key("end", Action.Code(END), 1.1f),
                Key("←", Action.Code(LEFT)), Key("↓", Action.Code(DOWN)), Key("→", Action.Code(RIGHT)),
            ),
        )
    }

    private fun punctuation(c: Char?) = when (c) {
        '`' -> 68; '-' -> 69; '=' -> 70; '[' -> 71; ']' -> 72; '\\' -> 73; ';' -> 74; '\'' -> 75; '/' -> 76
        ',' -> 55; '.' -> 56
        else -> 0
    }
}
