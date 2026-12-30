package com.naomi.duma

/**
 * One car command: English label/phrases the user may say or type,
 * keyword tokens for fuzzy matching, and the exact Chinese phrase
 * spoken to the car (after the 你好北鼻 wake phrase).
 */
data class CarCommand(
    val label: String,
    val chinese: String,
    val phrases: List<String>,
    val keywords: List<String>
)

object Commands {

    const val CAR_WAKE = "你好北鼻"

    val all: List<CarCommand> = listOf(
        CarCommand("Open windows", "打开所有车窗",
            listOf("open the windows", "open windows", "open all windows", "open all the windows"),
            listOf("open", "window")),
        CarCommand("Close windows", "关闭所有车窗",
            listOf("close the windows", "close windows", "close all windows", "close all the windows"),
            listOf("close", "window")),
        CarCommand("Open driver window", "打开主驾车窗",
            listOf("open driver window", "open the driver window", "open my window"),
            listOf("open", "driver", "window")),
        CarCommand("Close driver window", "关闭主驾车窗",
            listOf("close driver window", "close the driver window", "close my window"),
            listOf("close", "driver", "window")),
        CarCommand("Open sunroof", "打开天窗",
            listOf("open sunroof", "open the sunroof", "open roof"),
            listOf("open", "sunroof")),
        CarCommand("Close sunroof", "关闭天窗",
            listOf("close sunroof", "close the sunroof", "close roof"),
            listOf("close", "sunroof")),
        CarCommand("AC on", "打开空调",
            listOf("turn on air conditioning", "air conditioning on", "turn on the ac", "ac on", "open air conditioning"),
            listOf("air", "conditioning", "on")),
        CarCommand("AC off", "关闭空调",
            listOf("turn off air conditioning", "air conditioning off", "turn off the ac", "ac off", "close air conditioning"),
            listOf("air", "conditioning", "off")),
        CarCommand("Temperature up", "调高空调温度",
            listOf("temperature up", "make it warmer", "increase temperature", "raise temperature", "hotter"),
            listOf("temperature", "up")),
        CarCommand("Temperature down", "调低空调温度",
            listOf("temperature down", "make it cooler", "decrease temperature", "lower temperature", "colder"),
            listOf("temperature", "down")),
        CarCommand("Fan up", "风量调大",
            listOf("fan up", "increase fan", "more fan", "fan stronger"),
            listOf("fan", "up")),
        CarCommand("Fan down", "风量调小",
            listOf("fan down", "decrease fan", "less fan", "fan weaker"),
            listOf("fan", "down")),
        CarCommand("Open trunk", "打开后备箱",
            listOf("open trunk", "open the trunk", "open boot"),
            listOf("open", "trunk")),
        CarCommand("Lock doors", "锁车",
            listOf("lock doors", "lock the doors", "lock car", "lock the car"),
            listOf("lock", "door")),
        CarCommand("Unlock doors", "解锁车门",
            listOf("unlock doors", "unlock the doors", "unlock car", "unlock the car"),
            listOf("unlock", "door")),
        CarCommand("Play music", "播放音乐",
            listOf("play music", "play song", "resume music"),
            listOf("play", "music")),
        CarCommand("Pause music", "暂停音乐",
            listOf("pause music", "stop music", "pause song"),
            listOf("pause", "music")),
        CarCommand("Next song", "下一首",
            listOf("next song", "next track", "skip song"),
            listOf("next", "song")),
        CarCommand("Volume up", "音量调大",
            listOf("volume up", "louder", "increase volume", "turn volume up"),
            listOf("volume", "up")),
        CarCommand("Volume down", "音量调小",
            listOf("volume down", "quieter", "decrease volume", "turn volume down"),
            listOf("volume", "down")),
        CarCommand("Navigate home", "导航回家",
            listOf("navigate home", "go home", "take me home", "navigation home"),
            listOf("home")),
        CarCommand("Defrost", "打开前除霜",
            listOf("defrost", "front defrost", "clear windshield", "demist"),
            listOf("defrost")),
        CarCommand("Seat heating", "打开座椅加热",
            listOf("seat heating", "turn on seat heating", "heat my seat", "heated seat"),
            listOf("seat", "heating")),
        CarCommand("Seat ventilation", "打开座椅通风",
            listOf("seat ventilation", "turn on seat ventilation", "cool my seat", "seat cooling"),
            listOf("seat", "ventilation"))
    )

    /**
     * Grammar handed to Vosk in command mode. Every word here should be a
     * common English word likely present in the small model's lexicon.
     * "defrost"/"ventilation" are kept (they are ordinary dictionary words);
     * if Vosk logs an unknown-word warning, those commands still work from
     * the tap buttons and typed input.
     */
    val grammarPhrases: List<String> =
        all.flatMap { it.phrases } + listOf("[unk]")

    private fun normalize(text: String): String =
        text.lowercase()
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    /**
     * Keyword-scoring matcher shared by voice transcripts and typed input.
     * Exact phrase containment wins big; otherwise each keyword token found
     * in the input scores, with a bonus when ALL of a command's keywords hit.
     * Returns null when nothing scores confidently.
     */
    fun match(input: String): CarCommand? {
        val text = normalize(input)
        if (text.isEmpty()) return null
        val tokens = text.split(" ").toSet()

        var best: CarCommand? = null
        var bestScore = 0

        for (cmd in all) {
            var score = 0
            for (phrase in cmd.phrases) {
                val p = normalize(phrase)
                if (text == p) score = maxOf(score, 100)
                else if (text.contains(p)) score = maxOf(score, 80)
            }
            var hits = 0
            for (kw in cmd.keywords) {
                // substring hit covers plurals: "window" matches "windows"
                if (tokens.any { it.startsWith(kw) || kw.startsWith(it) && it.length >= 3 }) hits++
            }
            if (hits > 0) {
                score = maxOf(score, hits * 10)
                if (hits == cmd.keywords.size) score += 15
            }
            // Longer keyword sets are more specific; break ties toward them.
            if (score > bestScore ||
                (score == bestScore && best != null && cmd.keywords.size > best!!.keywords.size)
            ) {
                bestScore = score
                best = cmd
            }
        }
        // Require at least an exact-ish phrase or two keyword hits
        // (single-keyword commands like Defrost/Home pass on one hit + bonus).
        return if (bestScore >= 25) best else null
    }
}
