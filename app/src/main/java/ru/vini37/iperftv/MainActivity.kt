package ru.vini37.iperftv

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.*
import androidx.compose.material.TabRowDefaults.tabIndicatorOffset
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Улучшение (AppColors): все цвета приложения собраны в одном месте.
 * Значения те же, что были захардкожены раньше — визуально ничего не поменялось.
 */
object AppColors {
    val Background = Color(0xFF121212)     // фон всего экрана
    val Surface = Color(0xFF1E1E1E)        // фон вкладок и карточки лога
    val Accent = Color(0xFFBB86FC)         // фиолетовый акцент (индикатор вкладок, фокус)
    val ButtonIdle = Color(0xFF3700B3)     // кнопка START в покое
    val ButtonFocused = Color(0xFFBB86FC)  // кнопка в фокусе (пульт ТВ)
    val StopRed = Color(0xFFB00020)        // кнопка STOP во время теста
    val LogGreen = Color(0xFF4CAF50)       // зелёный моноширинный лог
    val FocusBorder = Color.Yellow         // жёлтая рамка фокуса
    val TextPrimary = Color.White          // основной текст
    val ScrollThumb = Color(0xFFB388FF)    // ползунок полосы прокрутки
    val ScrollTrack = Color(0x33FFFFFF)    // дорожка полосы прокрутки
}

/**
 * Главная (и единственная) Activity приложения.
 * Интерфейс полностью на Jetpack Compose, адаптирован под Android TV:
 *  - простой/продвинутый режим (вкладки);
 *  - кнопка START/STOP рядом с полем ввода;
 *  - область лога со своей полосой прокрутки (её можно тянуть курсором).
 *
 * Улучшение (ViewModel): состояние экрана (лог, isTesting, настройки) теперь
 * живёт в MainViewModel — оно переживает пересоздание Activity, а корутина
 * теста корректно привязана к жизненному циклу через viewModelScope.
 */
class MainActivity : ComponentActivity() {
    private lateinit var sharedPreferences: SharedPreferences

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        sharedPreferences = getSharedPreferences("IperfPrefs", Context.MODE_PRIVATE)

        // Убиваем "осиротевший" процесс iperf3 (например, сервер -s),
        // оставшийся от предыдущего запуска приложения.
        IperfRunner.killOrphanIfAny(this)

        // Возвращаем путь к нативной библиотеке libiperf3.so, которую Android
        // сам распаковал при установке в nativeLibraryDir.
        val iperfPath = IperfRunner.setupBinary(this)

        setContent {
            IperfTvTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = AppColors.Background
                ) {
                    IperfScreen(iperfPath, sharedPreferences)
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // При реальном закрытии приложения глушим запущенный процесс,
        // чтобы не оставлять сервер -s висеть на порту 5201.
        if (isFinishing) {
            IperfRunner.stop(this)
        }
    }
}

/** Тёмная тема приложения. */
@Composable
fun IperfTvTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colors = darkColors(
            primary = AppColors.Accent,
            background = AppColors.Background,
            surface = AppColors.Surface
        ),
        content = content
    )
}

/**
 * Улучшение (ViewModel): модель экрана.
 * Держит лог, флаг isTesting и настройки; тест запускается в viewModelScope,
 * поэтому состояние не теряется при пересоздании Activity.
 */
class MainViewModel(private val prefs: SharedPreferences) : ViewModel() {

    // Настройки, сохраняются между запусками приложения
    var ipAddress by mutableStateOf(
        prefs.getString("ip_address", "192.168.1.100") ?: "192.168.1.100"
    )
        private set
    var testType by mutableStateOf(prefs.getString("test_type", "Send") ?: "Send")
        private set
    var advancedParams by mutableStateOf(
        prefs.getString("advanced_params", "-c 192.168.1.100 -t 10") ?: "-c 192.168.1.100 -t 10"
    )
        private set

    // Улучшение (live-вывод): лог — Compose-состояние, обновляется построчно
    var log by mutableStateOf("Ready to start test")
        private set

    /** Улучшение (валидация IP): показать сообщение об ошибке в логе. */
    fun showInvalidIp() {
        log = "Error: invalid server IP address: \"$ipAddress\""
    }

    var isTesting by mutableStateOf(false)
        private set

    /** Сохраняем IP при вводе. */
    fun setIp(value: String) {
        ipAddress = value
        prefs.edit().putString("ip_address", value).apply()
    }

    /** Сохраняем направление теста. */
    fun updateTestType(value: String) {
        testType = value
        prefs.edit().putString("test_type", value).apply()
    }

    /** Сохраняем параметры Advanced Mode. */
    fun updateAdvancedParams(value: String) {
        advancedParams = value
        prefs.edit().putString("advanced_params", value).apply()
    }

    /**
     * Запускает тест в фоне; по завершении кладёт вывод в лог.
     * Каждая строка вывода iperf3 приходит в лог сразу (live),
     * а не одним куском после завершения.
     */
    fun runTest(context: Context, path: String, command: String) {
        if (isTesting) return
        isTesting = true
        log = "Running test...\n\n${prettyCommand(path, command)}"

        viewModelScope.launch {
            // Улучшение: чтение вывода процесса — на Dispatchers.IO
            val result = withContext(Dispatchers.IO) {
                val sb = StringBuilder()
                val res = IperfRunner.run(context, command) { line ->
                    // Улучшение (live-вывод): строка пришла — сразу показываем
                    synchronized(sb) { sb.append(line).append('\n') }
                    log = sb.toString()
                }
                res
            }
            // Улучшение (структурированный результат): отличаем остановку
            // пользователем от ошибки и ненулевого кода выхода
            log = when {
                result.stoppedByUser -> result.output.trimEnd() + "\n\n[Stopped by user]"
                result.isError && result.output.isBlank() ->
                    "Error: no output (exit code ${result.exitCode}).\n" +
                        "Check server availability and parameters."
                result.exitCode != 0 -> "${result.output.trimEnd()}\n[exit code ${result.exitCode}]"
                else -> result.output.trimEnd()
            }
            isTesting = false
        }
    }

    /** Останавливает текущий процесс (кнопка STOP) и дописывает пометку в лог. */
    fun stopTest(context: Context) {
        IperfRunner.stop(context)
        isTesting = false
        log = "$log\n\n[Stopped by user]"
    }

    companion object {
        // Для показа в логе: полный путь к бинарнику заменяем на "iperf3"
        fun prettyCommand(path: String, command: String): String {
            // Улучшение: защита от пустого path (иначе replace() заменит всё)
            if (path.isEmpty()) return command.replace(Regex("\\s+"), " ").trim()
            return command.replace(path, "iperf3").replace(Regex("\\s+"), " ").trim()
        }
    }
}

/**
 * Основной экран: заголовок, вкладки Simple/Advanced, строка ввода + кнопка START
 * и большая область вывода лога с полосой прокрутки.
 */
@Composable
fun IperfScreen(path: String, prefs: SharedPreferences) {
    val context = LocalContext.current

    // Улучшение (ViewModel): фабрика нужна, потому что у MainViewModel
    // конструктор с параметром (SharedPreferences)
    val vm: MainViewModel = viewModel(factory = viewModelFactory {
        initializer { MainViewModel(prefs) }
    })

    // Настройки больше не дублируются в Compose-состоянии — они в ViewModel,
    // но сохранение в SharedPreferences осталось как было (при каждом изменении)

    var selectedTab by remember { mutableStateOf(0) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Заголовок
        Text(
            text = "iPerf3 Network Test",
            fontSize = 20.sp,
            color = AppColors.TextPrimary,
            modifier = Modifier.padding(bottom = 8.dp)
        )

        // Вкладки Simple / Advanced
        TabRow(
            selectedTabIndex = selectedTab,
            backgroundColor = AppColors.Surface,
            contentColor = AppColors.TextPrimary,
            indicator = { tabPositions ->
                TabRowDefaults.Indicator(
                    Modifier.tabIndicatorOffset(tabPositions[selectedTab]),
                    color = AppColors.Accent
                )
            }
        ) {
            Tab(
                selected = selectedTab == 0,
                onClick = { if (!vm.isTesting) selectedTab = 0 },
                text = { Text("Simple Mode") }
            )
            Tab(
                selected = selectedTab == 1,
                onClick = { if (!vm.isTesting) selectedTab = 1 },
                text = { Text("Advanced Mode") }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        if (selectedTab == 0) {
            // Simple Mode: адрес сервера + кнопка START
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedTextField(
                    value = vm.ipAddress,
                    onValueChange = { vm.setIp(it) },
                    label = { Text("Server IP Address") },
                    modifier = Modifier.weight(1f),
                    enabled = !vm.isTesting,
                    // Улучшение: обязательный параметр enabled для этой перегрузки —
                    // именно его отсутствие ломало сборку (ошибка :267)
                    singleLine = true
                )

                Spacer(modifier = Modifier.width(8.dp))

                StartStopButton(
                    isTesting = vm.isTesting,
                    onClick = {
                        if (vm.isTesting) {
                            vm.stopTest(context)
                        } else {
                            // Улучшение (валидация IP): не даём протащить в команду
                            // лишние аргументы через поле ввода адреса
                            if (!IperfRunner.isValidHost(vm.ipAddress)) {
                                vm.showInvalidIp()
                                return@StartStopButton
                            }
                            // -R = reverse: сервер шлёт, клиент принимает (download)
                            val direction = if (vm.testType == "Receive") "-R" else ""
                            vm.runTest(
                                context,
                                path,
                                "$path -c ${vm.ipAddress} -t 10 $direction".trim()
                            )
                        }
                    }
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Выбор направления: Send (upload) или Receive (download).
            // Улучшение: вся строка кликабельна (toggleable) — удобно с пульта,
            // выбранная подпись подсвечивается акцентным цветом.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    modifier = Modifier
                        .toggleable(
                            value = vm.testType == "Send",
                            onValueChange = { if (!vm.isTesting) vm.updateTestType("Send") }
                        )
                        .padding(end = 16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        enabled = !vm.isTesting,
                        selected = vm.testType == "Send",
                        onClick = null
                    )
                    Text(
                        "Send (Upload)",
                        color = if (vm.testType == "Send") AppColors.Accent else AppColors.TextPrimary
                    )
                }
                Row(
                    modifier = Modifier.toggleable(
                        value = vm.testType == "Receive",
                        onValueChange = { if (!vm.isTesting) vm.updateTestType("Receive") }
                    ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        enabled = !vm.isTesting,
                        selected = vm.testType == "Receive",
                        onClick = null
                    )
                    Text(
                        "Receive (Download)",
                        color = if (vm.testType == "Receive") AppColors.Accent else AppColors.TextPrimary
                    )
                }
            }
        } else {
            // Advanced Mode: произвольные параметры iperf3 + кнопка START
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedTextField(
                    value = vm.advancedParams,
                    onValueChange = { vm.updateAdvancedParams(it) },
                    label = { Text("iperf3 Parameters") },
                    modifier = Modifier.weight(1f),
                    enabled = !vm.isTesting,
                    singleLine = true
                )

                Spacer(modifier = Modifier.width(8.dp))

                StartStopButton(
                    isTesting = vm.isTesting,
                    onClick = {
                        if (vm.isTesting) {
                            vm.stopTest(context)
                        } else {
                            vm.runTest(context, path, "$path ${vm.advancedParams}")
                        }
                    }
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Область вывода логов с полосой прокрутки
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            backgroundColor = AppColors.Surface,
            shape = RoundedCornerShape(8.dp)
        ) {
            ScrollableLog(
                log = vm.log,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp)
            )
        }
    }
}

/**
 * Улучшение (устранение дублирования): общая кнопка START/STOP.
 * Логика фокуса и цветов вынесена сюда из Simple/Advanced режимов —
 * поведение рамки/цвета при фокусе сохранено 1:1 как было.
 */
@Composable
fun StartStopButton(isTesting: Boolean, onClick: () -> Unit) {
    var isButtonFocused by remember { mutableStateOf(false) }
    Button(
        onClick = onClick,
        modifier = Modifier
            .height(56.dp)
            .onFocusChanged { isButtonFocused = it.isFocused }
            .border(
                width = if (isButtonFocused) 3.dp else 0.dp,
                color = if (isButtonFocused) AppColors.FocusBorder else Color.Transparent,
                shape = MaterialTheme.shapes.medium
            ),
        colors = ButtonDefaults.buttonColors(
            backgroundColor = when {
                isTesting -> AppColors.StopRed
                isButtonFocused -> AppColors.ButtonFocused
                else -> AppColors.ButtonIdle
            }
        )
    ) {
        Text(
            text = if (isTesting) "STOP" else "START",
            fontSize = 16.sp,
            color = AppColors.TextPrimary
        )
    }
}

/**
 * Прокручиваемая область лога со своей полосой прокрутки справа.
 * Колесо мыши и D-pad (вверх/вниз, PageUp/PageDown) работают через verticalScroll,
 * курсор мыши — через перетаскивание ползунка.
 */
@Composable
fun ScrollableLog(
    log: String,
    modifier: Modifier = Modifier
) {
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()

    Box(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(end = 26.dp) // оставляем место под полосу прокрутки
                .verticalScroll(scrollState)
                .onKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    when (event.key) {
                        Key.DirectionDown -> { scope.launch { scrollState.animateScrollBy(120f) }; true }
                        Key.DirectionUp -> { scope.launch { scrollState.animateScrollBy(-120f) }; true }
                        Key.PageDown -> { scope.launch { scrollState.animateScrollBy(700f) }; true }
                        Key.PageUp -> { scope.launch { scrollState.animateScrollBy(-700f) }; true }
                        else -> false
                    }
                }
                .focusable()
        ) {
            // Моноширинный шрифт, чтобы таблица iperf3 не «плыла»
            Text(
                text = log,
                fontSize = 13.sp,
                lineHeight = 16.sp,
                color = AppColors.LogGreen,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.fillMaxWidth()
            )
        }

        // Полоса прокрутки показывается, только если контент не помещается
        if (scrollState.maxValue > 0) {
            LogScrollbar(
                scrollState = scrollState,
                scope = scope,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .width(18.dp)
            )
        }
    }
}

/**
 * Полоса прокрутки для [ScrollableLog].
 *  - высота ползунка = доля видимой области от всего контента;
 *  - положение ползунка привязано к scrollState.value (ездит при прокрутке);
 *  - ползунок можно тащить курсором, клик по дорожке прыгает в это место.
 */
@Composable
private fun LogScrollbar(
    scrollState: ScrollState,
    scope: CoroutineScope,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current

    BoxWithConstraints(modifier = modifier) {
        val viewportPx = constraints.maxHeight.toFloat()
        val maxScroll = scrollState.maxValue
        if (viewportPx <= 0f || maxScroll <= 0) return@BoxWithConstraints

        val contentPx = maxScroll + viewportPx
        val minThumbPx = with(density) { 40.dp.toPx() }.coerceAtMost(viewportPx)
        val thumbPx = (viewportPx * viewportPx / contentPx).coerceIn(minThumbPx, viewportPx)
        val maxTopPx = (viewportPx - thumbPx).coerceAtLeast(0f)

        // Текущее положение ползунка в пикселях
        val ratio = (scrollState.value.toFloat() / maxScroll).coerceIn(0f, 1f)
        val thumbTopPx = maxTopPx * ratio

        // Точка захвата: смещение курсора внутри ползунка при старте перетаскивания
        val grab = remember { mutableStateOf<Float?>(null) }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(maxScroll, viewportPx, thumbPx) {
                    detectDragGestures(
                        onDragStart = { start ->
                            val curTop = maxTopPx * (scrollState.value.toFloat() / maxScroll)
                            if (start.y in curTop..(curTop + thumbPx)) {
                                // Схватили ползунок
                                grab.value = start.y - curTop
                            } else {
                                // Клик по дорожке — прыжок к этой позиции и захват
                                grab.value = thumbPx / 2f
                                val newTop = (start.y - thumbPx / 2f).coerceIn(0f, maxTopPx)
                                val target = (newTop / maxTopPx * maxScroll).toInt()
                                scope.launch { scrollState.scrollTo(target) }
                            }
                        },
                        onDragEnd = { grab.value = null },
                        onDragCancel = { grab.value = null },
                        onDrag = { change, _ ->
                            change.consume()
                            val g = grab.value ?: (thumbPx / 2f)
                            val newTop = (change.position.y - g).coerceIn(0f, maxTopPx)
                            val target = (newTop / maxTopPx * maxScroll).toInt()
                            scope.launch { scrollState.scrollTo(target) }
                        }
                    )
                }
        ) {
            // Дорожка полосы прокрутки
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 4.dp)
                    .background(AppColors.ScrollTrack, RoundedCornerShape(5.dp))
            )
            // Сам ползунок
            Box(
                modifier = Modifier
                    .offset { IntOffset(0, thumbTopPx.roundToInt()) }
                    .padding(horizontal = 4.dp)
                    .fillMaxWidth()
                    .height(with(density) { thumbPx.toDp() })
                    .background(AppColors.ScrollThumb, RoundedCornerShape(5.dp))
            )
        }
    }
}
