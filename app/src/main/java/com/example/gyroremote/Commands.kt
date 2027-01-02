package com.example.gyroremote

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/** Що попросили голосом. */
enum class Ask {
    STOP, RESUME, CANCEL, YES, NO,
    FORWARD, BACK, LEFT, RIGHT, AROUND, TURN_CLOCK, TURN_NORTH, SLOWER, FASTER,
    GO, GO_BASE, SAVE_POINT, DELETE_POINT, LIST_POINTS, WHERE_POINT,
    LOOP, LIST_MARKERS, WHAT_MARKER,
    PARK_ON, PARK_OFF, AHEAD,
    WHERE_AM_I, BATTERY, WHAT_HAPPENED, SAVE_NORTH, WHERE_NORTH,
    LOCK, UNLOCK, MOTORS, HELLO, HELP
}

/** number - години або кола; clockwise - напрямок периметра, null - не сказали. */
class Heard(val ask: Ask, val point: String? = null, val number: Int = 0, val clockwise: Boolean? = null)

/**
 * Розбір голосових команд і тексти відповідей. Без Android, щоб перевіряти тестами.
 *
 * У відповідях робота навмисно нема слів "стоп", "стій" і "зупинись": інакше він почув би
 * сам себе і зупинився.
 */
object Commands {
    class Row(val group: String, val say: String, val reply: String, val note: String = "")

    private val STOP_WORDS = setOf("стоп", "стій", "зупинись", "зупинися")

    private val PHRASES: List<Pair<String, Ask>> = listOf(
        "продовжуй" to Ask.RESUME, "їдь далі" to Ask.RESUME,
        "скасуй" to Ask.CANCEL,
        "вперед" to Ask.FORWARD, "їдь вперед" to Ask.FORWARD, "уперед" to Ask.FORWARD, "їдь прямо" to Ask.FORWARD, "прямо" to Ask.FORWARD,
        "назад" to Ask.BACK, "їдь назад" to Ask.BACK,
        "ліворуч" to Ask.LEFT, "наліво" to Ask.LEFT, "поверни ліворуч" to Ask.LEFT, "повернись ліворуч" to Ask.LEFT, "поверни наліво" to Ask.LEFT,
        "праворуч" to Ask.RIGHT, "направо" to Ask.RIGHT, "поверни праворуч" to Ask.RIGHT, "повернись праворуч" to Ask.RIGHT, "поверни направо" to Ask.RIGHT,
        "розвернись" to Ask.AROUND, "розвернися" to Ask.AROUND,
        "повільніше" to Ask.SLOWER, "швидше" to Ask.FASTER,
        "їдь на базу" to Ask.GO_BASE, "додому" to Ask.GO_BASE,
        "запам'ятай точку" to Ask.SAVE_POINT, "нова точка" to Ask.SAVE_POINT,
        "які є точки" to Ask.LIST_POINTS,
        "які є мітки" to Ask.LIST_MARKERS, "що це за мітка" to Ask.WHAT_MARKER,
        "увімкни парктронік" to Ask.PARK_ON, "парктронік увімкнути" to Ask.PARK_ON,
        "вимкни парктронік" to Ask.PARK_OFF, "парктронік вимкнути" to Ask.PARK_OFF,
        "що попереду" to Ask.AHEAD,
        "де ти" to Ask.WHERE_AM_I, "де ми" to Ask.WHERE_AM_I, "де я" to Ask.WHERE_AM_I, "який заряд" to Ask.BATTERY, "що сталося" to Ask.WHAT_HAPPENED,
        "запам'ятай північ" to Ask.SAVE_NORTH, "де північ" to Ask.WHERE_NORTH, "повернись на північ" to Ask.TURN_NORTH,
        "заблокувати голосові команди" to Ask.LOCK, "розблокувати голосові команди" to Ask.UNLOCK,
        "увімкни мотори" to Ask.MOTORS, "вимкни мотори" to Ask.MOTORS,
        "привіт" to Ask.HELLO, "чуєш мене" to Ask.HELLO,
        "допоможи" to Ask.HELP
    )

    private val HOURS = listOf(
        "одну", "дві", "три", "чотири", "п'ять", "шість", "сім", "вісім", "дев'ять", "десять", "одинадцять", "дванадцять"
    )
    private val LAPS = listOf("одне коло" to 1, "два кола" to 2, "три кола" to 3, "чотири кола" to 4, "п'ять кіл" to 5)

    private fun hourPhrase(h: Int) = "повернись на ${HOURS[h - 1]} " + if (h == 1) "годину" else if (h in 2..4) "години" else "годин"

    fun clean(s: String) = digits(s.lowercase()).replace(Regex("[’ʼ`‘]"), "'").replace(Regex("[^а-щьюяєіїґ' ]"), " ")
        .replace(Regex(" +"), " ").trim()

    /** Google пише числа цифрами: «на 3 години», «3:00», «2 кола». Повертаємо їх словами. */
    private fun digits(s: String): String {
        if (s.none { it.isDigit() }) return s
        return s.replace(Regex("(\\d{1,2}):00")) { it.groupValues[1] + " години" }
            .replace(Regex("(\\d{1,2})(\\s*)(\\p{L}*)")) { m ->
                val n = m.groupValues[1].toInt()
                val next = m.groupValues[3]
                val word = when {
                    next.startsWith("годин") -> HOURS.getOrNull(n - 1)
                    next.startsWith("кол") || next.startsWith("кіл") -> LAPS.firstOrNull { it.second == n }?.first?.substringBefore(' ')
                    else -> MALE.getOrNull(n)
                }
                (word ?: "") + " " + next
            }
    }

    /** Чи це звертання до робота: «Степане», «Степану» і слово з однією хибною літерою теж рахуються. */
    fun isName(word: String, names: List<String>) = names.map(::clean).any { n ->
        word == n || n.length >= 4 && (word.startsWith(n) && word.length <= n.length + 1 && word != "робота" || word.length >= 4 && word[0] == n[0] && far(word, n) <= 1 && word != "робота")
    }

    // ==================== Назви точок ====================

    private val LETTERS = mapOf(
        "а" to "а", "б" to "бе", "в" to "ве", "г" to "ге", "ґ" to "ґе", "д" to "де", "е" to "е", "є" to "є", "ж" to "же",
        "з" to "зе", "и" to "и", "і" to "і", "ї" to "ї", "й" to "йот", "к" to "ка", "л" to "ел", "м" to "ем", "н" to "ен",
        "о" to "о", "п" to "пе", "р" to "ер", "с" to "ес", "т" to "те", "у" to "у", "ф" to "еф", "х" to "ха", "ц" to "це"
    )

    /** Як назву можуть вимовити: сама назва, назва літери, "до кухні" замість "кухня". */
    fun spoken(name: String): List<String> {
        val n = clean(name)
        if (n.isEmpty()) return emptyList()
        LETTERS[n]?.let { return if (it == n) listOf(n) else listOf(it, n) }
        val words = n.split(" ")
        if (words.size > 1) return listOf(n)
        val forms = linkedSetOf(n)
        val root = n.dropLast(1)
        when {
            n.endsWith("я") -> forms += listOf(root + "і", root + "ї")
            n.endsWith("а") -> {
                forms += listOf(root + "и", root + "і", root + "у")
                if (n.endsWith("ка")) forms += root + "и"
            }
            n.endsWith("о") || n.endsWith("е") -> forms += listOf(root + "а", root + "у", root + "я")
            n.endsWith("ь") || n.endsWith("й") -> forms += listOf(root + "я", root + "ю", root + "і")
            n.endsWith("і") || n.endsWith("и") -> forms += listOf(root + "ей", root)
            else -> forms += listOf(n + "у", n + "а", n + "і")
        }
        return forms.toList()
    }

    private fun findPoint(said: String, points: List<String>): String? {
        if (said.isEmpty()) return null
        points.firstOrNull { said in spoken(it) }?.let { return it }
        // трохи недочув: шукаємо найсхожішу назву, але не серед однобуквених
        return points.filter { clean(it).length > 2 }
            .map { p -> p to spoken(p).minOf { far(it, said).toDouble() / maxOf(it.length, said.length) } }
            .filter { it.second <= 0.3 }.minByOrNull { it.second }?.first
    }

    // ==================== Слова, які чекаємо ====================

    /** Усі фрази для розпізнавача: що менше варіантів, то точніше він чує. */
    fun grammar(names: List<String>, needName: Boolean, points: List<String>): List<String> {
        val body = ArrayList<String>()
        PHRASES.forEach { body += it.first }
        body += listOf("периметр", "периметр за годинником", "периметр проти годинника", "периметр без зупинки")
        LAPS.forEach { body += "периметр ${it.first}" }
        for (h in 1..12) body += hourPhrase(h)
        for (p in points) for (s in spoken(p)) body += listOf("їдь до $s", "їдь до точки $s", "де $s", "де точка $s", "видали точку $s")
        val out = LinkedHashSet<String>()
        out += STOP_WORDS
        out += listOf("так", "ні")
        for (b in body) {
            for (n in names) out += "$n $b"
            if (!needName) out += b
        }
        out += names
        return out.toList()
    }

    /** Чи є в почутому наказ зупинитись. Перевіряється ще до кінця фрази. */
    fun isStop(text: String) = clean(text).split(" ").any { it in STOP_WORDS }

    // ==================== Розбір ====================

    /**
     * names - на які імена озивається; needName - без імені слухає лише СТОП і відповіді так/ні.
     * null - сказане не для робота.
     */
    fun parse(text: String, names: List<String>, needName: Boolean, points: List<String>): Heard? {
        val words = clean(text).split(" ").filter { it.isNotEmpty() }
        if (words.isEmpty()) return null
        if (words.any { it in STOP_WORDS }) return Heard(Ask.STOP)
        if (words == listOf("так")) return Heard(Ask.YES)
        if (words == listOf("ні")) return Heard(Ask.NO)
        val at = words.indexOfLast { isName(it, names) }
        if (at < 0 && needName) return null
        val said = words.drop(at + 1).joinToString(" ")
        if (said.isEmpty()) return if (at >= 0) Heard(Ask.HELLO) else null

        for (start in listOf("їдь до точки ", "їдь на точку ", "їдь до ")) if (said.startsWith(start)) {
            val p = said.removePrefix(start)
            return if (p == "бази") Heard(Ask.GO_BASE) else Heard(Ask.GO, findPoint(p, points) ?: "")
        }
        if (said.startsWith("видали точку")) return Heard(Ask.DELETE_POINT, findPoint(said.removePrefix("видали точку").trim(), points) ?: "")
        PHRASES.firstOrNull { it.first == said }?.let { return Heard(it.second) }
        for (start in listOf("де точка ", "де ")) if (said.startsWith(start)) {
            findPoint(said.removePrefix(start), points)?.let { return Heard(Ask.WHERE_POINT, it) }
        }
        if (said.startsWith("периметр")) {
            val n = if (said.contains("без зупинки")) 0 else LAPS.firstOrNull { said.contains(it.first) }?.second ?: 1
            val side = if (said.contains("проти")) false else if (said.contains("за годинник")) true else null
            return Heard(Ask.LOOP, number = n, clockwise = side)
        }
        for (h in 12 downTo 1) if (Regex("(повернись|поверни|повернися) на ${HOURS[h - 1]} годин.*").matches(said)) return Heard(Ask.TURN_CLOCK, number = h)
        // недочув одну-дві літери - ще зрозуміємо, більше - ні
        val best = PHRASES.minByOrNull { far(it.first, said) } ?: return null
        val limit = if (best.first.length < 8) 1 else 2
        return if (far(best.first, said) <= limit) Heard(best.second) else null
    }

    /** Скільки літер різниться. */
    internal fun far(a: String, b: String): Int {
        var row = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val next = IntArray(b.length + 1)
            next[0] = i
            for (j in 1..b.length) {
                next[j] = min(min(next[j - 1], row[j]) + 1, row[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            row = next
        }
        return row[b.length]
    }

    // ==================== Числа словами ====================

    private val MALE = listOf(
        "нуль", "один", "два", "три", "чотири", "п'ять", "шість", "сім", "вісім", "дев'ять", "десять", "одинадцять",
        "дванадцять", "тринадцять", "чотирнадцять", "п'ятнадцять", "шістнадцять", "сімнадцять", "вісімнадцять", "дев'ятнадцять", "двадцять"
    )

    /** Число, сказане словом, до двадцяти. */
    fun number(word: String): Int? = MALE.indexOf(word).takeIf { it >= 0 } ?: HOURS.indexOf(word).takeIf { it >= 0 }?.plus(1)

    private fun form(n: Int, one: String, few: String, many: String) = when {
        n % 100 in 11..14 -> many
        n % 10 == 1 -> one
        n % 10 in 2..4 -> few
        else -> many
    }

    fun meters(d: Double): String {
        if (d < 0.95) {
            val cm = maxOf(10, (d * 10).roundToInt() * 10)
            return "$cm сантиметрів"
        }
        val half = (d * 2).roundToInt()
        val n = half / 2
        if (half % 2 == 0) return (MALE.getOrNull(n) ?: "$n") + " " + form(n, "метр", "метри", "метрів")
        return if (n == 1) "півтора метра" else (MALE.getOrNull(n) ?: "$n") + " з половиною " + form(n, "метри", "метри", "метрів")
    }

    fun percent(n: Int) = "$n " + form(n, "відсоток", "відсотки", "відсотків")

    /** turn - кут до цілі, плюс - ліворуч. Дванадцята година - прямо. */
    fun hour(turn: Double): Int {
        val h = ((-Math.toDegrees(turn) / 30).roundToInt() % 12 + 12) % 12
        return if (h == 0) 12 else h
    }

    fun clock(turn: Double): String {
        val h = hour(turn)
        return "на ${HOURS[h - 1]} " + form(h, "годину", "години", "годин")
    }

    /** Кут повороту для "повернись на три години"; плюс - ліворуч. */
    fun hourTurn(h: Int): Double = wrapAngle(-Math.toRadians(h % 12 * 30.0))

    fun speed(cmPerSecond: Double): String {
        val tenths = (cmPerSecond * 0.36).roundToInt()
        return if (tenths % 10 == 0) "${tenths / 10} ${form(tenths / 10, "кілометр", "кілометри", "кілометрів")} на годину"
        else "${tenths / 10} і ${tenths % 10} кілометра на годину"
    }

    /** Назва так, щоб синтезатор її вимовив: "Б" він інакше читає як звук. */
    fun aloud(name: String): String = LETTERS[clean(name)] ?: name

    // ==================== Список для друку й екрана довідки ====================

    val TABLE: List<Row> = listOf(
        Row("Безпека", "Стоп  /  Стій  /  Зупинись", "Стою.", "Діє завжди, без імені, навіть коли команди заблоковано"),
        Row("Безпека", "Робот, продовжуй", "Продовжую.", "Їде далі туди, куди їхав до зупинки"),
        Row("Безпека", "Робот, скасуй", "Скасовано.", "Забуває, куди їхав"),
        Row("Рух", "Робот, вперед", "Їду вперед на один метр."),
        Row("Рух", "Робот, назад", "Їду назад на один метр. Ззаду я не бачу."),
        Row("Рух", "Робот, ліворуч  /  наліво", "Повертаю ліворуч.", "На 90 градусів, на місці"),
        Row("Рух", "Робот, праворуч  /  направо", "Повертаю праворуч.", "На 90 градусів, на місці"),
        Row("Рух", "Робот, розвернись", "Розвертаюсь."),
        Row("Рух", "Робот, повернись на три години", "Повертаюсь на три години.", "12 годин - прямо, 3 - праворуч, 6 - позаду, 9 - ліворуч"),
        Row("Рух", "Робот, повільніше", "Швидкість 0 і 7 кілометра на годину."),
        Row("Рух", "Робот, швидше", "Швидкість 1 і 4 кілометра на годину."),
        Row("Точки", "Робот, запам'ятай точку", "Як її назвати?  →  Точку кухня записано.", "Назву кажи після запитання, одним словом"),
        Row("Точки", "Робот, їдь до кухні  /  їдь до точки Б", "Їду до точки кухня. Три метри."),
        Row("Точки", "Робот, їдь на базу  /  додому", "Їду до точки база. Два метри.", "Їде до точки з назвою «База»"),
        Row("Точки", "Робот, де кухня", "Кухня на дві години, три метри."),
        Row("Точки", "Робот, які є точки", "Є точки: а, бе, кухня."),
        Row("Точки", "Робот, видали точку кухня", "Видалити точку кухня? Скажи так або ні.", "Видаляє лише після «Так»"),
        Row("Периметр", "Робот, периметр", "Їду по периметру, одне коло.", "У той бік, який вибрано на екрані"),
        Row("Периметр", "Робот, периметр за годинником", "Їду по периметру за годинником, одне коло."),
        Row("Периметр", "Робот, периметр проти годинника", "Їду по периметру проти годинника, одне коло."),
        Row("Периметр", "Робот, периметр три кола", "Їду по периметру, три кола.", "Від одного до п'яти кіл або «периметр без зупинки»"),
        Row("Мітки", "Робот, які є мітки", "Є мітки: мітка 0, двері."),
        Row("Мітки", "Робот, що це за мітка", "Це двері, до неї півтора метра."),
        Row("Парктронік", "Робот, увімкни парктронік", "Парктронік увімкнено."),
        Row("Парктронік", "Робот, вимкни парктронік", "Парктронік вимкнено."),
        Row("Парктронік", "Робот, що попереду", "Попереду перешкода, 80 сантиметрів.", "Якщо чисто: «Перешкод не бачу, але можу помилятись.»"),
        Row("Стан", "Робот, де ти", "Я за два метри від точки кухня."),
        Row("Стан", "Робот, який заряд", "Заряд телефона 47 відсотків.", "Заряд акумулятора робота телефон не знає"),
        Row("Стан", "Робот, що сталося", "Останнє попередження: загубив місце."),
        Row("Стан", "Робот, привіт  /  чуєш мене", "Чую."),
        Row("Стан", "Робот, допоможи", "Кажи: вперед, назад, їдь до точки, периметр, де ти."),
        Row("Північ", "Робот, запам'ятай північ", "Північ запам'ятав.", "Спершу спрямуй камеру на північ"),
        Row("Північ", "Робот, де північ", "Північ на шість годин."),
        Row("Північ", "Робот, повернись на північ", "Повертаюсь на північ."),
        Row("Замок", "Робот, заблокувати голосові команди", "Команди заблоковано.", "Після цього діють лише «Стоп» і розблокування"),
        Row("Замок", "Робот, розблокувати голосові команди", "Команди розблоковано."),
        Row("Мотори", "Робот, увімкни мотори", "Мотори голосом не вмикаю. Постав мене рівно і торкнись кнопки Нога.", "Так задумано: мотори вмикає лише палець"),
        Row("Розмова", "Робот, що ти робиш", "Балансую і чекаю на команду.", "Відповідає за тим, що робить насправді. Відповіді щоразу різні"),
        Row("Розмова", "Робот, що нового", "Сьогодні я 3 рази їздив сам. Пам'ятаю 5 точок."),
        Row("Розмова", "Робот, як справи", "Добре, дякую. А в тебе?"),
        Row("Розмова", "Робот, хто ти  /  як тебе звати", "Я робот на двох колесах і вчуся їздити сам."),
        Row("Розмова", "Робот, котра година", "Зараз 10 годин 20 хвилин."),
        Row("Розмова", "Робот, який сьогодні день", "Сьогодні субота, 2 січня."),
        Row("Розмова", "Робот, що ти бачиш", "Бачу кімнату, стіни й підлогу."),
        Row("Розмова", "Робот, розкажи анекдот  /  розкажи казку  /  заспівай", "Я хотів стати пилососом, але не втягнувся."),
        Row("Розмова", "Робот, скільки буде 7 помножити на 8", "Буде 56."),
        Row("Розмова", "Робот, підкинь монетку  /  кинь кубик", "Орел."),
        Row("Розмова", "Робот, мені нудно  /  мені сумно", "Можу розповісти анекдот або проїхатись периметром."),
        Row("Розмова", "Робот, дякую  /  молодець", "Завжди радий."),
        Row("Розмова", "Робот, добраніч  /  бувай", "На добраніч. Я посторожу."),
        Row("Розмова", "Твої власні запитання", "Твої власні відповіді", "Додай у вікні «Голос»: «Свої запитання»")
    )
}
