package ru.vini37.iperftv

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader

/**
 * Обёртка над нативным бинарником iperf3:
 *  - распаковывает его из assets в filesDir и выдаёт права на запуск;
 *  - запускает команду и читает вывод в фоновом потоке;
 *  - следит за процессом и умеет убивать его (STOP / осиротевший процесс).
 */
object IperfRunner {

    // Увеличиваем это число, когда заменяем бинарник в assets на другую версию —
    // тогда старая копия в filesDir будет перезаписана.
    private const val ASSET_VERSION = 1
    private const val PREFS_NAME = "IperfBinary"
    private const val KEY_VERSION = "version"
    private const val KEY_LAST_PID = "last_pid"

    @Volatile
    private var currentProcess: Process? = null

    /** Распаковывает iperf3 под текущую ABI и возвращает полный путь к нему. */
    fun setupBinary(context: Context): String {
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        val assetPath = when {
            abi.contains("arm64") -> "aarch64-linux-android/iperf3"
            abi.contains("armeabi") || abi.contains("arm") -> "armv7a-linux-androideabi/iperf3"
            abi.contains("x86_64") -> "x86_64-linux-android/iperf3"
            abi.contains("x86") -> "i686-linux-android/iperf3"
            else -> "aarch64-linux-android/iperf3"
        }

        val file = File(context.filesDir, "iperf3")
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val needCopy = !file.exists() || file.length() == 0L ||
                prefs.getInt(KEY_VERSION, 0) != ASSET_VERSION

        if (needCopy) {
            try {
                context.assets.open(assetPath).use { input ->
                    FileOutputStream(file).use { output -> input.copyTo(output) }
                }
                file.setExecutable(true, false)
                prefs.edit().putInt(KEY_VERSION, ASSET_VERSION).apply()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return file.absolutePath
    }

    /** Запущен ли сейчас процесс iperf3. */
    fun isRunning(): Boolean = currentProcess?.isAlive == true

    /**
     * Вызывать один раз при старте приложения: убивает процесс iperf3,
     * оставшийся от предыдущего запуска (например, если приложение было
     * закрыто во время работы сервера -s), и ждёт освобождения порта.
     */
    fun killOrphanIfAny(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val pid = prefs.getInt(KEY_LAST_PID, -1)
        if (pid > 0) {
            killByPid(pid)
            prefs.edit().remove(KEY_LAST_PID).apply()
            // Даём ядру время закрыть сокет и освободить порт 5201
            try {
                Thread.sleep(300)
            } catch (_: InterruptedException) {
            }
        }
    }

    /** Явная остановка текущего теста/сервера (кнопка STOP). */
    fun stop(context: Context) {
        try {
            currentProcess?.destroy()
        } catch (_: Exception) {
        }
        currentProcess = null
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(KEY_LAST_PID).apply()
    }

    /**
     * Запускает полную команду (первый аргумент — путь к iperf3),
     * возвращает её вывод целиком.
     *
     * @param timeoutSeconds сторожевой таймер: по истечении процесс будет убит.
     */
    fun run(context: Context, command: String, timeoutSeconds: Long = 3600): String {
        // Разбиваем команду на аргументы (с учётом кавычек и лишних пробелов)
        val args = tokenize(command)
        if (args.isEmpty()) return "Error: empty command."

        val binary = File(args[0])
        if (!binary.exists() || !binary.canExecute()) {
            return "Error: iperf3 binary not found or not executable:\n${binary.absolutePath}"
        }

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        return try {
            val process = ProcessBuilder(args)
                .redirectErrorStream(true)
                .start()

            currentProcess = process
            // Сохраняем PID — по нему потом найдём и убьём осиротевший процесс
            val pid = extractPid(process)
            if (pid > 0) prefs.edit().putInt(KEY_LAST_PID, pid).apply()

            // Читаем вывод в отдельном потоке, чтобы не блокировать waitFor()
            val output = StringBuilder()
            val readerThread = Thread {
                try {
                    BufferedReader(InputStreamReader(process.inputStream)).use { r ->
                        var line: String?
                        while (r.readLine().also { line = it } != null) {
                            synchronized(output) { output.append(line).append('\n') }
                        }
                    }
                } catch (_: IOException) {
                    // процесс убит снаружи (stop()) — это нормально
                }
            }
            readerThread.start()

            // Сторожевой таймер (работает на всех версиях Android)
            val watchdog = Thread {
                try {
                    Thread.sleep(timeoutSeconds * 1000)
                    process.destroy()
                } catch (_: InterruptedException) {
                }
            }
            watchdog.isDaemon = true
            watchdog.start()

            val exitCode = process.waitFor()
            watchdog.interrupt()
            readerThread.join(2000)

            currentProcess = null
            prefs.edit().remove(KEY_LAST_PID).apply()

            val text = synchronized(output) { output.toString() }.trimEnd()
            when {
                text.isEmpty() ->
                    "Error: no output (exit code $exitCode).\nCheck server availability and parameters."
                exitCode != 0 ->
                    "$text\n[exit code $exitCode]"
                else -> text
            }
        } catch (e: Exception) {
            currentProcess = null
            "Execution error: ${e.message}"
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
     */
    private fun tokenize(cmd: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quote = '\u0000'
        var inToken = false

        for (ch in cmd) {
            when {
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
}
