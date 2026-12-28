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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Главная (и единственная) Activity приложения.
 * Интерфейс полностью на Jetpack Compose, адаптирован под Android TV:
 *  - простой/продвинутый режим (вкладки);
 *  - кнопка START/STOP рядом с полем ввода;
 *  - область лога со своей полосой прокрутки (её можно тянуть курсором).
 */
class MainActivity : ComponentActivity() {
    private lateinit var sharedPreferences: SharedPreferences

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        sharedPreferences = getSharedPreferences("IperfPrefs", Context.MODE_PRIVATE)

        // Убиваем "осиротевший" процесс iperf3 (например, сервер -s),
        // оставшийся от предыдущего запуска приложения.
        IperfRunner.killOrphanIfAny(this)

        // Распаковываем бинарник iperf3 из assets (если ещё не распакован)
        val iperfPath = IperfRunner.setupBinary(this)

        setContent {
            IperfTvTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color(0xFF121212)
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
            primary = Color(0xFFBB86FC),
            background = Color(0xFF121212),
            surface = Color(0xFF1E1E1E)
        ),
        content = content
    )
}

/**
 * Основной экран: заголовок, вкладки Simple/Advanced, строка ввода + кнопка START
 * и большая область вывода лога с полосой прокрутки.
 */
@Composable
fun IperfScreen(path: String, prefs: SharedPreferences) {
    val context = LocalContext.current

    // Настройки, сохраняются между запусками приложения
    var ipAddress by remember { mutableStateOf(prefs.getString("ip_address", "192.168.1.100") ?: "192.168.1.100") }
    var testType by remember { mutableStateOf(prefs.getString("test_type", "Send") ?: "Send") }
    var advancedParams by remember { mutableStateOf(prefs.getString("advanced_params", "-c 192.168.1.100 -t 10") ?: "-c 192.168.1.100 -t 10") }

    var log by remember { mutableStateOf("Ready to start test") }
    var isTesting by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableStateOf(0) }

    val scope = rememberCoroutineScope()

    // Для показа в логе: полный путь к бинарнику заменяем на "iperf3"
    fun prettyCommand(command: String): String =
        command.replace(path, "iperf3").replace(Regex("\\s+"), " ").trim()

    /** Запускает тест в фоне; по завершении кладёт вывод в лог. */
    fun runTest(command: String) {
        if (isTesting) return
        isTesting = true
        scope.launch {
            log = "Running test...\n\n${prettyCommand(command)}"
            val result = withContext(Dispatchers.IO) { IperfRunner.run(context, command) }
            log = result
            isTesting = false
        }
    }

    /** Останавливает текущий процесс (кнопка STOP) и дописывает пометку в лог. */
    fun stopTest() {
        IperfRunner.stop(context)
        isTesting = false
        log = "$log\n\n[Stopped by user]"
    }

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
            color = Color.White,
            modifier = Modifier.padding(bottom = 8.dp)
        )

        // Вкладки Simple / Advanced
        TabRow(
            selectedTabIndex = selectedTab,
            backgroundColor = Color(0xFF1E1E1E),
            contentColor = Color.White,
            indicator = { tabPositions ->
                TabRowDefaults.Indicator(
                    Modifier.tabIndicatorOffset(tabPositions[selectedTab]),
                    color = Color(0xFFBB86FC)
                )
            }
        ) {
            Tab(
                selected = selectedTab == 0,
                onClick = { if (!isTesting) selectedTab = 0 },
                text = { Text("Simple Mode") }
            )
            Tab(
                selected = selectedTab == 1,
                onClick = { if (!isTesting) selectedTab = 1 },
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
                    value = ipAddress,
                    onValueChange = {
                        ipAddress = it
                        prefs.edit().putString("ip_address", it).apply()
                    },
                    label = { Text("Server IP Address") },
                    modifier = Modifier.weight(1f),
                    enabled = !isTesting
                )

                Spacer(modifier = Modifier.width(8.dp))

                // Кнопка START/STOP с заметной рамкой при фокусе (важно для пульта ТВ)
                var isButtonFocused by remember { mutableStateOf(false) }
                Button(
                    onClick = {
                        if (isTesting) {
                            stopTest()
                        } else {
                            // -R = reverse: сервер шлёт, клиент принимает (download)
                            val direction = if (testType == "Receive") "-R" else ""
                            runTest("$path -c $ipAddress -t 10 $direction")
                        }
                    },
                    modifier = Modifier
                        .height(56.dp)
                        .onFocusChanged { isButtonFocused = it.isFocused }
                        .border(
                            width = if (isButtonFocused) 3.dp else 0.dp,
                            color = if (isButtonFocused) Color.Yellow else Color.Transparent,
                            shape = MaterialTheme.shapes.medium
                        ),
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = when {
                            isTesting -> Color(0xFFB00020)
                            isButtonFocused -> Color(0xFFBB86FC)
                            else -> Color(0xFF3700B3)
                        }
                    )
                ) {
                    Text(
                        text = if (isTesting) "STOP" else "START",
                        fontSize = 16.sp,
                        color = Color.White
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Выбор направления: Send (upload) или Receive (download)
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(
                    enabled = !isTesting,
                    selected = testType == "Send",
                    onClick = {
                        testType = "Send"
                        prefs.edit().putString("test_type", "Send").apply()
                    }
                )
                Text("Send (Upload)", color = Color.White, modifier = Modifier.padding(end = 16.dp))

                RadioButton(
                    enabled = !isTesting,
                    selected = testType == "Receive",
                    onClick = {
                        testType = "Receive"
                        prefs.edit().putString("test_type", "Receive").apply()
                    }
                )
                Text("Receive (Download)", color = Color.White)
            }
        } else {
            // Advanced Mode: произвольные параметры iperf3 + кнопка START
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedTextField(
                    value = advancedParams,
                    onValueChange = {
                        advancedParams = it
                        prefs.edit().putString("advanced_params", it).apply()
                    },
                    label = { Text("iperf3 Parameters") },
                    modifier = Modifier.weight(1f),
                    enabled = !isTesting
                )

                Spacer(modifier = Modifier.width(8.dp))

                var isButtonFocused by remember { mutableStateOf(false) }
                Button(
                    onClick = {
                        if (isTesting) {
                            stopTest()
                        } else {
                            runTest("$path $advancedParams")
                        }
                    },
                    modifier = Modifier
                        .height(56.dp)
                        .onFocusChanged { isButtonFocused = it.isFocused }
                        .border(
                            width = if (isButtonFocused) 3.dp else 0.dp,
                            color = if (isButtonFocused) Color.Yellow else Color.Transparent,
                            shape = MaterialTheme.shapes.medium
                        ),
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = when {
                            isTesting -> Color(0xFFB00020)
                            isButtonFocused -> Color(0xFFBB86FC)
                            else -> Color(0xFF3700B3)
                        }
                    )
                ) {
                    Text(
                        text = if (isTesting) "STOP" else "START",
                        fontSize = 16.sp,
                        color = Color.White
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Область вывода логов с полосой прокрутки
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            backgroundColor = Color(0xFF1E1E1E),
            shape = RoundedCornerShape(8.dp)
        ) {
            ScrollableLog(
                log = log,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp)
            )
        }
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
                color = Color.Green,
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
                    .background(Color(0x33FFFFFF), RoundedCornerShape(5.dp))
            )
            // Сам ползунок
            Box(
                modifier = Modifier
                    .offset { IntOffset(0, thumbTopPx.roundToInt()) }
                    .padding(horizontal = 4.dp)
                    .fillMaxWidth()
                    .height(with(density) { thumbPx.toDp() })
                    .background(Color(0xFFB388FF), RoundedCornerShape(5.dp))
            )
        }
    }
}
