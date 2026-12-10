package com.talebook.app.reader.tts

/**
 * 给 OpenAI 那一类接口（`/audio/speech`、`/chat/completions`）准备要念的文本。
 *
 * 这类模型（小米 MiMo、自建的 Kokoro 之类）对中文标点没有把握：！、？、……、——、「」《》
 * 这些常被当成符号念出来，听起来就是一声怪响（手机内置和 Edge 不会，它们自带中文语音前端）。
 * 所以先把它们换成模型一定认得的写法：
 *
 * - 先按 [REPLACES] 换：中文特有的标点里，该停顿的换成 ASCII 的 `. , ; :`，
 *   带语气的换成 `! ?`，引号、书名号、括号、间隔号这些只做装饰的换成空格
 *   （换成空格而不是直接删掉，是怕前后两个字被连成一个词）；
 * - 全角区的其余字符（U+FF01–U+FF5E，含全角数字字母和标点）折成对应的 ASCII：
 *   全角数字被这类模型念出来往往是一个数字一个数字地念；
 * - 认不出来的符号一律换成空格：宁可少念一个符号，也别把它念出声。
 *
 * 还有一条在调用方那边：只有符号、没有字的一句（「……」「——」这种）不送去朗读，
 * 那种一句在内置引擎上是静音，在这些模型上就是把符号念出来。见 [isSpeakable]。
 *
 * 手机内置和 Edge 不走这里：中文的语气还得靠 ！？这些符号。
 * 要是遇到某个服务连 ASCII 的 `! ?` 也要念出来，把 REPLACES 里那两条改成逗号就行。
 */
object TtsApiText {

    /** 有没有可念的内容：一个字母、数字或汉字都没有，这一句就不用送去朗读了。 */
    fun isSpeakable(text: String): Boolean = text.any { char -> char.isLetterOrDigit() }

    /** 把原文改成这类接口念得对的写法；返回空字符串表示这一句没有可念的字。 */
    fun prepare(text: String): String {
        if (text.isBlank()) return ""
        val out = StringBuilder(text.length)
        for (char in text) {
            val replaced = REPLACES[char]
            val folded = foldFullWidth(char)
            when {
                replaced != null -> out.append(replaced)
                folded != null -> out.append(folded)
                char.code < 0x80 -> out.append(char)
                char.isLetterOrDigit() -> out.append(char)
                Character.isWhitespace(char) -> out.append(' ')
                else -> out.append(' ')
            }
        }
        return tidy(out.toString())
    }

    /** 停顿和语气的字符：连着好几个的在 [tidy] 里合成一个。 */
    private const val PAUSES = ",.!?;:"

    /** 中文标点 → 模型认得的写法。全角区里那些不用 special-case 的（！？，．：；０–９）由 [foldFullWidth] 折成 ASCII。 */
    private val REPLACES: Map<Char, String> = mapOf(
        // 句末、句中的停顿
        '。' to ".",
        '、' to ",",
        // 破折号、省略号：都是停顿
        '—' to ",", '―' to ",", '–' to ",", '─' to ",", '━' to ",",
        '…' to ",", '‥' to ",", '⋯' to ",",
        // 只做装饰的：引号、书名号、括号、间隔号
        '“' to " ", '”' to " ", '‘' to " ", '’' to " ",
        '「' to " ", '」' to " ", '『' to " ", '』' to " ",
        '《' to " ", '》' to " ", '〈' to " ", '〉' to " ",
        '（' to " ", '）' to " ", '【' to " ", '】' to " ", '〔' to " ", '〕' to " ",
        '·' to " ", '・' to " ", '‧' to " ", '•' to " ",
        '«' to " ", '»' to " "
    )

    /**
     * 全角区（U+FF01–U+FF5E）折成 ASCII：！→ ! ，？→ ? ，０–９ → 0–9，ａ–ｚ → a–z。
     * 界面上说「地址填到 /v 为止」这类提示里的全角字符也跟着变短，模型也更认得。
     */
    private fun foldFullWidth(char: Char): Char? {
        if (char.code !in 0xFF01..0xFF5E) return null
        return (char.code - 0xFEE0).toChar()
    }

    /**
     * 收尾：连续的停顿合成一个，句首不留标点（去掉引号、破折号留下的痕迹），
     * 句末的语气标点留着 —— 那是问句、感叹句语气的来源。
     */
    private fun tidy(text: String): String {
        val out = StringBuilder(text.length)
        var lastWasPause = false
        var lastWasSpace = false
        for (char in text) {
            when {
                char == ' ' -> {
                    if (out.isNotEmpty() && !lastWasSpace) out.append(char)
                    lastWasSpace = true
                    lastWasPause = false
                }

                char in PAUSES -> {
                    if (out.isNotEmpty() && !lastWasPause && !lastWasSpace) out.append(char)
                    lastWasPause = true
                    lastWasSpace = false
                }

                else -> {
                    out.append(char)
                    lastWasPause = false
                    lastWasSpace = false
                }
            }
        }
        return out.toString().trim()
    }
}
