package ru.vini37.iperftv

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader

/**
 * Обёртка над нативным бинарником iperf3:
 *  - бинарник лежит в APK как нативная библиотека (jniLibs/<abi>/libiperf3.so),
 *    поэтому Android сам распаковывает его при установке в nativeLibraryDir
 *    с системным SELinux-контекстом — это обходит запрет на создание сокетов,
 *    с которым падают бинарники, вручную скопированные в filesDir на некоторых
 *    прошивках Android TV (Permission denied / Bad file descriptor);
 *  - запускает команду и читает вывод в фоновом потоке;
 *  - следит за процессом и умеет убивать его (STOP / осиротевший процесс).
 */
object IperfRunner {

    private const val PREFS_NAME = "IperfBinary"
    private const val KEY_LAST_PID = "last_pid"

    @Volatile
    private var currentProcess: Process? = null

    /**
     * Флаг "остановлено пользователем". Нужен, чтобы [run] корректно
     * сообщил наверх, что вывод оборван кнопкой STOP, а не упал сам.
     * @Volatile — читается/пишется из разных потоков (UI и reader).
     */
    @Volatile
    private var stoppedByUser: Boolean = false

    /**
     * Структурированный результат запуска iperf3 вместо сырой строки:
     * UI может сам решить, как показать остановку/ошибку/ненулевой код.
     */
    data class IperfResult(
        val output: String,
        val exitCode: Int,
        val stoppedByUser: Boolean,
        val error: String? = null
    ) {
        val isError: Boolean get() = error != null || (exitCode != 0 && !stoppedByUser)
    }

    /**
     * Возвращает путь к нативной библиотеке libiperf3.so, которую Android
     * сам распаковал при установке APK (nativeLibraryDir). Копировать файл
     * и выставлять права вручную больше не нужно — это делает система.
     */
    fun setupBinary(context: Context): String {
        val path = File(context.applicationInfo.nativeLibraryDir, "libiperf3.so")
        if (!path.exists()) {
            android.util.Log.e("IperfRunner", "libiperf3.so not found at ${path.absolutePath}")
        }
        return path.absolutePath
    }

    /** Запущен ли сейчас процесс iperf3. */
    fun isRunning(): Boolean = currentProcess?.isAlive == true

    /**
     * Проверяем по /proc/<pid>/cmdline, что процесс с этим PID — действительно
     * наш iperf3. PID-ы в Linux переиспользуются: если приложение перезапустилось
     * спустя время, сохранённый PID может указывать уже на ЧУЖОЙ процесс
     * (вплоть до системного), и вслепую делать ему SIGKILL нельзя.
     */
    private fun isIperfProcess(pid: Int): Boolean {
        return try {
            val cmdline = File("/proc/$pid/cmdline").readBytes()
                .toString(Charsets.UTF_8)
                .substringBefore('\u0000') // аргументы разделены нулевыми байтами
            // первый аргумент командной строки — путь к бинарнику, оканчивается на libiperf3.so
            cmdline.substringAfterLast('/').startsWith("libiperf3.so")
        } catch (_: Exception) {
            false // процесса нет / нет прав читать /proc — убивать точно нечего
        }
    }

    /**
     * Ждём, пока ядро реально закроет сокет и освободит порт 5201,
     * вместо фиксированного sleep: на медленных ТВ-боксах 300 мс может
     * не хватить, а на быстрых — зря тормозим холодный старт.
     * Максимум ~1.2 с, проверяем каждые 100 мс.
     */
    private fun waitForPortFree(context: Context, port: Int = 5201) {
        val deadline = System.currentTimeMillis() + 1200
        while (System.currentTimeMillis() < deadline) {
            if (isPortBusy(context, port)) {
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                    return
                }
            } else {
                return
            }
        }
    }

    /**
     * Занят ли TCP-порт: парсим /proc/net/tcp и /proc/net/tcp6
     * (поля: local_address вида "AABBCCDD:1451" — 1451 hex = 5201).
     * Состояния LISTEN (0A) и всё, что держит соединение, нас интересуют.
     */
    private fun isPortBusy(context: Context, port: Int): Boolean {
        val hexPort = "%04X".format(port)
        for (f in listOf("/proc/net/tcp", "/proc/net/tcp6")) {
            try {
                File(f).useLines { lines ->
                    for (line in lines.drop(1)) { // первая строка — заголовок
                        val cols = line.trim().split(Regex("\\s+"))
                        if (cols.size > 3) {
                            val local = cols[1].substringAfterLast(':')
                            val state = cols[3]
                            // 0A = LISTEN; для клиента важно и ESTABLISHED (01), но
                            // после kill процесса соединений с его сокетами быть не должно
                            if (local.equals(hexPort, ignoreCase = true) && state == "0A") return true
                        }
                    }
                }
            } catch (_: Exception) {
                // нет доступа к /proc/net — просто считаем, что порт свободен
            }
        }
        return false
    }

    /**
     * Вызывать один раз при старте приложения: убивает процесс iperf3,
     * оставшийся от предыдущего запуска (например, если приложение было
     * закрыто во время работы сервера -s), и ждёт освобождения порта.
     */
    fun killOrphanIfAny(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val pid = prefs.getInt(KEY_LAST_PID, -1)
        if (pid > 0) {
            // Сначала убеждаемся, что под сохранённым PID всё ещё наш iperf3,
            // и только потом убиваем (защита от переиспользованного PID)
            if (isIperfProcess(pid)) {
                killByPid(pid)
                try {
                    android.os.Process.killProcess(pid) // дополнительная страховка через фреймворк
                } catch (_: Exception) {
                }
                prefs.edit().remove(KEY_LAST_PID).apply()
                // Даём ядру время закрыть сокет и освободить порт 5201
                waitForPortFree(context)
            } else {
                // PID уже чужой или мёртвый — просто забываем его
                prefs.edit().remove(KEY_LAST_PID).apply()
            }
        }
    }

    /**
     * Явная остановка текущего теста/сервера (кнопка STOP).
     * Сначала SIGTERM (destroy), затем, если процесс не умер за 2 секунды,
     * — SIGKILL: iperf3 в режиме сервера может игнорировать TERM.
     */
    fun stop(context: Context) {
        stoppedByUser = true
        val process = currentProcess
        try {
            process?.destroy()
        } catch (_: Exception) {
        }
        // "Ремень безопасности": добиваем SIGKILL'ом из отдельного демона-потока,
        // чтобы stop() не блокировал UI на время льготного периода
        if (process != null) {
            val pid = extractPid(process)
            Thread {
                try {
                    // 2 секунды на корректное завершение после SIGTERM
                    val deadline = System.currentTimeMillis() + 2000
                    while (process.isAlive && System.currentTimeMillis() < deadline) {
                        Thread.sleep(100)
                    }
                    if (process.isAlive && pid > 0) killByPid(pid)
                } catch (_: InterruptedException) {
                }
            }.apply { isDaemon = true }.start()
        }
        currentProcess = null
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(KEY_LAST_PID).apply()
    }

    /**
     * Запускает полную команду (первый аргумент — путь к iperf3),
     * возвращает структурированный результат.
     *
     * @param timeoutSeconds сторожевой таймер: по истечении процесс будет убит.
     * @param onLine колбэк для каждой строки вывода в реальном времени.
     *        Вызывается из фонового reader-потока! Вызывающая сторона обязана
     *        сама позаботиться о потокобезопасной доставке в UI (например,
     *        через StateFlow или postValue).
     */
    fun run(
        context: Context,
        command: String,
        timeoutSeconds: Long = 3600,
        onLine: ((String) -> Unit)? = null
    ): IperfResult {
        // Сбрасываем флаг остановки на старте нового запуска
        stoppedByUser = false

        // Разбиваем команду на аргументы (с учётом кавычек и лишних пробелов)
        val args = tokenize(command)
        if (args.isEmpty()) {
            return IperfResult("Error: empty command.", -1, false, error = "empty command")
        }

        val binary = File(args[0])
        if (!binary.exists() || !binary.canExecute()) {
            val msg = "Error: iperf3 binary not found or not executable:\n${binary.absolutePath}"
            return IperfResult(msg, -1, false, error = "binary not found")
        }

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        return try {
            val processBuilder = ProcessBuilder(args)
                .redirectErrorStream(true)

            // iperf3 жёстко использует "/tmp/iperf3.XXXXXX" (mkstemp) для
            // временного файла при создании нового потока (test stream).
            // На Android каталога /tmp не существует, из-за чего падает
            // с ошибками "unable to create a new stream: No such file or
            // directory / Permission denied / Bad file descriptor" —
            // именно это и происходило на некоторых приставках.
            // iperf3 проверяет переменные окружения TMPDIR/TEMP/TMP и
            // использует их вместо /tmp, если они заданы — перенаправляем
            // на cacheDir приложения, он гарантированно доступен на запись.
            val tmpDir = context.cacheDir.absolutePath
            val env = processBuilder.environment()
            env["TMPDIR"] = tmpDir
            env["TEMP"] = tmpDir
            env["TMP"] = tmpDir

            val process = processBuilder.start()

            currentProcess = process
            // Сохраняем PID — по нему потом найдём и убьём осиротевший процесс
            val pid = extractPid(process)
            if (pid > 0) prefs.edit().putInt(KEY_LAST_PID, pid).apply()

            // Читаем вывод в отдельном потоке, чтобы не блокировать waitFor().
            // Каждая строка сразу отдаётся в onLine — лог в UI обновляется live,
            // а не одним куском после завершения теста.
            val output = StringBuilder()
            val readerThread = Thread {
                try {
                    BufferedReader(InputStreamReader(process.inputStream)).use { r ->
                        var line: String?
                        while (r.readLine().also { line = it } != null) {
                            synchronized(output) { output.append(line).append('\n') }
                            try {
                                onLine?.invoke(line ?: "")
                            } catch (_: Exception) {
                                // колбэк не должен ронять reader-поток
                            }
                        }
                    }
                } catch (_: IOException) {
                    // процесс убит снаружи (stop()) — это нормально
                }
            }
            readerThread.start()

            // Сторожевой таймер (работает на всех версиях Android).
            // Улучшение: сначала SIGTERM (destroy), через 3 секунды — SIGKILL,
            // чтобы зависший iperf3 не держал пайп вечно.
            val watchdog = Thread {
                try {
                    Thread.sleep(timeoutSeconds * 1000)
                    if (process.isAlive) {
                        process.destroy()
                        if (pid > 0) {
                            Thread.sleep(3000)
                            if (process.isAlive) killByPid(pid)
                        }
                    }
                } catch (_: InterruptedException) {
                }
            }
            watchdog.isDaemon = true
            watchdog.start()

            val exitCode = process.waitFor()
            watchdog.interrupt()
            readerThread.join(5000)

            currentProcess = null
            prefs.edit().remove(KEY_LAST_PID, ).apply()

            val text = synchronized(output) { output.toString() }.trimEnd()

            // Остановка кнопкой — не ошибка: помечаем результат флагом
            if (stoppedByUser) {
                return IperfResult(text, exitCode, stoppedByUser = true)
            }
            when {
                text.isEmpty() ->
                    IperfResult(
                        "Error: no output (exit code $exitCode).\nCheck server availability and parameters.",
                        exitCode, false, error = "no output"
                    )
                exitCode != 0 ->
                    IperfResult("$text\n[exit code $exitCode]", exitCode, false)
                else -> IperfResult(text, exitCode, false)
            }
        } catch (e: Exception) {
            currentProcess = null
            IperfResult("Execution error: ${e.message}", -1, false, error = e.message)
        }
    }

    /** Убивает процесс по PID через нативный системный вызов. */
    private fun killByPid(pid: Int) {
        try {
            Os.kill(pid, OsConstants.SIGKILL)
        } catch (_: Exception) {
            // процесса уже нет — игнорируем
        }
    }

    /**
     * Достаём PID процесса без прямой ссылки на Process.pid() (она есть
     * только в Java 9 / Android API 26, и на некоторых конфигурациях
     * компиляции не резолвится). Пробуем по очереди:
     *  1) публичный метод Process.pid() (если есть в рантайме);
     *  2) поля pid / nativePid / mPid у реализации.
     */
    private fun extractPid(process: Process): Int {
        // 1) метод pid() через рефлексию по классу Process
        try {
            val m = Process::class.java.getMethod("pid")
            val v = m.invoke(process)
            if (v is Number) return v.toInt()
        } catch (_: Throwable) {
        }

        // 2) поля реализации (java.lang.ProcessImpl)
        for (name in arrayOf("pid", "nativePid", "mPid")) {
            try {
                val f = process.javaClass.getDeclaredField(name)
                f.isAccessible = true
                val v = f.get(process)
                if (v is Number) return v.toInt()
            } catch (_: Throwable) {
            }
        }
        return -1
    }

    /**
     * Разбивает строку на аргументы, учитывая кавычки и лишние пробелы.
     * Нужно, чтобы двойные пробелы не давали пустых аргументов,
     * а `-c "My PC"` работал как один аргумент.
     *
     * Улучшение: добавлена поддержка обратного слэша (\") для экранирования
     * кавычек внутри кавычек и слитной формы `-c"My PC"`.
     */
    private fun tokenize(cmd: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quote = '\u0000'
        var inToken = false
        var escaped = false

        for (ch in cmd) {
            when {
                escaped -> {
                    // Экранированный символ идёт в аргумент «как есть»
                    cur.append(ch)
                    escaped = false
                }
                ch == '\\' && quote != '\u0000' -> {
                    // Обратный слэш значим только внутри кавычек
                    escaped = true
                    inToken = true
                }
                quote != '\u0000' -> {
                    // Внутри кавычек: закрывающая кавычка завершает группу,
                    // остальные символы (включая пробелы) идут в аргумент
                    if (ch == quote) quote = '\u0000' else cur.append(ch)
                    inToken = true
                }
                ch == '"' || ch == '\'' -> {
                    // Открывающая кавычка — начинаем группу
                    quote = ch
                    inToken = true
                }
                ch.isWhitespace() -> {
                    // Пробел вне кавычек — конец аргумента
                    if (inToken) {
                        out.add(cur.toString())
                        cur.setLength(0)
                        inToken = false
                    }
                }
                else -> {
                    cur.append(ch)
                    inToken = true
                }
            }
        }
        if (inToken) out.add(cur.toString())
        return out
    }

    /**
     * Проверка корректности IP-адреса/имени хоста перед подстановкой в команду
     * (Simple Mode). Защищает от того, чтобы в поле IP не утащили
     * дополнительные аргументы вида "1.2.3.4 -P 100": после валидации
     * подставлять значение в команду безопасно.
     * Разрешаем IPv4, IPv6 (в скобках или без) и обычные hostname.
     */
    private val HOST_REGEX = Regex(
        """^(\d{1,3}(\.\d{1,3}){3}|\[[0-9A-Fa-f:.]+\]|[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)*)$"""
    )

    fun isValidHost(host: String): Boolean {
        val h = host.trim()
        if (h.isEmpty() || h.length > 253) return false
        if (!HOST_REGEX.matches(h)) return false
        // Для IPv4 дополнительно проверяем, что каждый октет <= 255
        if (Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(h)) {
            return h.split('.').all { it.toInt() in 0..255 }
        }
        return true
    }
}
