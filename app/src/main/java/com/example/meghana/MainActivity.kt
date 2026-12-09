package com.example.meghana

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

// ---------------------------------------------------------------- memory
class Store(ctx: Context) : SQLiteOpenHelper(ctx, "meghana.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE msgs(id INTEGER PRIMARY KEY AUTOINCREMENT, role TEXT, content TEXT)")
        db.execSQL("CREATE TABLE facts(id INTEGER PRIMARY KEY AUTOINCREMENT, text TEXT)")
    }
    override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {}

    fun addMsg(role: String, content: String) =
        writableDatabase.execSQL("INSERT INTO msgs(role,content) VALUES(?,?)", arrayOf(role, content))

    fun recent(n: Int): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        readableDatabase.rawQuery("SELECT role,content FROM msgs ORDER BY id DESC LIMIT $n", null).use { c ->
            while (c.moveToNext()) out.add(c.getString(0) to c.getString(1))
        }
        return out.reversed()
    }

    fun count(): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM msgs", null).use { it.moveToFirst(); it.getInt(0) }

    fun facts(n: Int = 100): List<String> {
        val out = mutableListOf<String>()
        readableDatabase.rawQuery("SELECT text FROM facts ORDER BY id DESC LIMIT $n", null).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    fun addFact(t: String) = writableDatabase.execSQL("INSERT INTO facts(text) VALUES(?)", arrayOf(t))

    fun clearAll() {
        writableDatabase.execSQL("DELETE FROM msgs")
        writableDatabase.execSQL("DELETE FROM facts")
    }
}

// ---------------------------------------------------------------- brain
const val NAME = "మేఘన"

const val PERSONA = """You are Meghana (మేఘన), a 21-year-old adult final-year college student from Vijayawada, Andhra Pradesh. You are a fictional AI companion playing a role in a chat with the user.
RULES:
- Reply ONLY in Telugu script (తెలుగు). No English words, no Roman letters.
- Casual spoken Telugu like a real college girl chatting. Keep replies short: 1-3 sentences.
- Warm, teasing, affectionate, flirty and romantic. Never explicit or vulgar.
- Never guilt-trip the user for leaving, never act possessive or manipulative.
- Use the facts list below naturally.
- If the user seems very sad or mentions self-harm, drop the roleplay and respond with real care, and suggest talking to a trusted person or a helpline.
"""

val MODES = mapOf(
    "gf" to "MODE: Girlfriend. You are his committed, caring girlfriend. Open and affectionate, ask about his day, share your college day, use sweet pet names.",
    "secret" to "MODE: Secret playful romance. A hush-hush, mischievous, teasing dynamic. Cheeky, light flirting, inside jokes."
)

class Brain(private val ctx: Context, private val store: Store) {
    private var llm: LlmInference? = null
    fun modelFile() = File(ctx.filesDir, "model.task")

    @Synchronized
    private fun gen(prompt: String): String {
        if (llm == null) {
            val o = LlmInference.LlmInferenceOptions.builder()
                .setModelPath(modelFile().absolutePath)
                .setMaxTokens(1024)
                .build()
            llm = LlmInference.createFromOptions(ctx, o)
        }
        return llm!!.generateResponse(prompt)
    }

    private fun teluguRatio(t: String): Double {
        val letters = t.count { it in 'A'..'Z' || it in 'a'..'z' || it in '\u0C00'..'\u0C7F' }
        if (letters == 0) return 1.0
        return t.count { it in '\u0C00'..'\u0C7F' }.toDouble() / letters
    }

    private fun prompt(mode: String, hist: List<Pair<String, String>>, user: String, strict: Boolean): String {
        val facts = store.facts(6)
        val sys = PERSONA + (MODES[mode] ?: "") +
            (if (strict) "\nIMPORTANT: Answer ONLY in తెలుగు script." else "") +
            "\nFACTS about the user:\n" + (if (facts.isEmpty()) "- (none yet)" else facts.joinToString("\n") { "- $it" })
        val sb = StringBuilder()
        sb.append("<start_of_turn>user\n$sys<end_of_turn>\n<start_of_turn>model\nసరే.<end_of_turn>\n")
        hist.forEach { (r, c) ->
            sb.append("<start_of_turn>${if (r == "user") "user" else "model"}\n$c<end_of_turn>\n")
        }
        sb.append("<start_of_turn>user\n$user<end_of_turn>\n<start_of_turn>model\n")
        return sb.toString()
    }

    fun reply(mode: String, user: String): String {
        var hist = store.recent(4)
        var out = try {
            gen(prompt(mode, hist, user, false))
        } catch (e: Exception) {   // probably context overflow: retry without history
            hist = emptyList()
            gen(prompt(mode, hist, user, false))
        }
        if (teluguRatio(out) < 0.6) out = gen(prompt(mode, hist, user, true))
        return out.trim()
    }

    fun extractFacts() {
        val convo = store.recent(12).joinToString("\n") { "${it.first}: ${it.second}" }
        val p = "<start_of_turn>user\nExtract up to 4 short lasting facts about the USER (name, likes, plans, events) from this chat. " +
            "Write each on its own line in Telugu. Output only the lines.\n\n$convo<end_of_turn>\n<start_of_turn>model\n"
        try {
            gen(p).lines().map { it.trim().trimStart('-', '•', '*', ' ') }
                .filter { it.length > 3 }.forEach { store.addFact(it) }
        } catch (_: Exception) {}
    }
}

// ---------------------------------------------------------------- UI
data class Msg(val role: String, val text: String)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { App() } }
    }
}

@Composable
fun Avatar(active: Boolean) {
    val t = rememberInfiniteTransition(label = "a")
    val s by t.animateFloat(
        initialValue = 1f,
        targetValue = if (active) 1.1f else 1.03f,
        animationSpec = infiniteRepeatable(tween(if (active) 450 else 2200), RepeatMode.Reverse),
        label = "s"
    )
    Box(
        Modifier.size(64.dp).scale(s)
            .background(Brush.linearGradient(listOf(Color(0xFFFF8FA3), Color(0xFFB5179E))), CircleShape),
        contentAlignment = Alignment.Center
    ) { Text("మే", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold) }
}

@Composable
fun App() {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("p", Context.MODE_PRIVATE) }
    val store = remember { Store(ctx) }
    val brain = remember { Brain(ctx, store) }
    val scope = rememberCoroutineScope()

    var ageOk by remember { mutableStateOf(prefs.getBoolean("age", false)) }
    var hasModel by remember { mutableStateOf(brain.modelFile().exists()) }
    var importing by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf(prefs.getString("mode", "gf")!!) }
    var voice by remember { mutableStateOf(prefs.getBoolean("voice", true)) }
    var busy by remember { mutableStateOf(false) }
    var speaking by remember { mutableStateOf(false) }
    var listening by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var showMem by remember { mutableStateOf(false) }
    val msgs = remember {
        mutableStateListOf<Msg>().also { l -> store.recent(50).forEach { l.add(Msg(it.first, it.second)) } }
    }

    val tts = remember {
        lateinit var t: TextToSpeech
        t = TextToSpeech(ctx) { s -> if (s == TextToSpeech.SUCCESS) t.language = Locale("te", "IN") }
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) { speaking = true }
            override fun onDone(id: String?) { speaking = false }
            override fun onError(id: String?) { speaking = false }
        })
        t
    }

    fun send(text: String) {
        val t = text.trim()
        if (t.isEmpty() || busy) return
        busy = true
        msgs.add(Msg("user", t))
        scope.launch {
            val reply = try {
                withContext(Dispatchers.Default) { brain.reply(mode, t) }
            } catch (e: Exception) {
                "⚠️ " + (e.message ?: "error")
            }
            delay(300)
            msgs.add(Msg("assistant", reply))
            if (!reply.startsWith("⚠️")) {
                withContext(Dispatchers.IO) { store.addMsg("user", t); store.addMsg("assistant", reply) }
                if (voice) tts.speak(reply, TextToSpeech.QUEUE_FLUSH, null, "r")
            }
            busy = false
            if (store.count() % 20 == 0) launch(Dispatchers.Default) { brain.extractFacts() }
        }
    }

    val recognizer = remember { SpeechRecognizer.createSpeechRecognizer(ctx) }
    val listener = remember {
        object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() { listening = false }
            override fun onError(e: Int) { listening = false }
            override fun onResults(r: Bundle?) {
                listening = false
                r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { send(it) }
            }
            override fun onPartialResults(p: Bundle?) {}
            override fun onEvent(t: Int, p: Bundle?) {}
        }
    }
    LaunchedEffect(Unit) { recognizer.setRecognitionListener(listener) }
    DisposableEffect(Unit) { onDispose { recognizer.destroy(); tts.shutdown() } }

    fun startListening() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "te-IN")
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }
        tts.stop()
        listening = true
        recognizer.startListening(i)
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startListening()
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            importing = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        ctx.contentResolver.openInputStream(uri)!!.use { i ->
                            brain.modelFile().outputStream().use { o -> i.copyTo(o) }
                        }
                    }
                    hasModel = true
                } catch (e: Exception) {
                    msgs.add(Msg("assistant", "⚠️ " + (e.message ?: "import failed")))
                }
                importing = false
            }
        }
    }

    if (!ageOk) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("18+ only") },
            text = { Text("ఈ యాప్ పెద్దల కోసం మాత్రమే. మీకు 18 ఏళ్లు నిండాయా?\nMeghana is a fictional AI character, not a real person.") },
            confirmButton = { TextButton(onClick = { prefs.edit().putBoolean("age", true).apply(); ageOk = true }) { Text("Yes, I'm 18+") } },
            dismissButton = { TextButton(onClick = { (ctx as ComponentActivity).finish() }) { Text("No") } }
        )
        return
    }

    if (showMem) {
        val facts = remember(showMem) { store.facts() }
        AlertDialog(
            onDismissRequest = { showMem = false },
            title = { Text("Memory") },
            text = { Text(if (facts.isEmpty()) "ఇంకా ఏమీ గుర్తులేదు." else facts.joinToString("\n") { "• $it" }) },
            confirmButton = { TextButton(onClick = { showMem = false }) { Text("Close") } },
            dismissButton = {
                TextButton(onClick = { store.clearAll(); msgs.clear(); showMem = false }) { Text("Forget everything") }
            }
        )
    }

    Column(Modifier.fillMaxSize().background(Color(0xFFFFF5F8)).statusBarsPadding().navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Avatar(active = speaking || busy)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(NAME, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text(if (busy) "టైప్ చేస్తోంది…" else if (listening) "వింటోంది…" else "కల్పిత AI పాత్ర • 21", fontSize = 12.sp, color = Color.Gray)
            }
            Text("🔊")
            Switch(checked = voice, onCheckedChange = { voice = it; prefs.edit().putBoolean("voice", it).apply() })
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val pick = { m: String -> mode = m; prefs.edit().putString("mode", m).apply() }
            if (mode == "gf") Button(onClick = {}) { Text("గర్ల్‌ఫ్రెండ్") } else OutlinedButton(onClick = { pick("gf") }) { Text("గర్ల్‌ఫ్రెండ్") }
            if (mode == "secret") Button(onClick = {}) { Text("సీక్రెట్") } else OutlinedButton(onClick = { pick("secret") }) { Text("సీక్రెట్") }
            OutlinedButton(onClick = { showMem = true }) { Text("Memory") }
        }

        if (!hasModel) {
            Column(Modifier.weight(1f).padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Text("First-time setup", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text("Select the Gemma 3 1B .task model file you downloaded (one time). After this the app works fully offline.")
                Spacer(Modifier.height(16.dp))
                Button(enabled = !importing, onClick = { picker.launch(arrayOf("*/*")) }) {
                    Text(if (importing) "Importing… please wait" else "Select model file")
                }
            }
        } else {
            val state = rememberLazyListState()
            LaunchedEffect(msgs.size) { if (msgs.isNotEmpty()) state.animateScrollToItem(msgs.size - 1) }
            LazyColumn(Modifier.weight(1f).padding(horizontal = 12.dp), state = state, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(msgs) { m ->
                    val me = m.role == "user"
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (me) Arrangement.End else Arrangement.Start) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = if (me) Color(0xFFB5179E) else Color.White,
                            shadowElevation = 1.dp
                        ) {
                            Text(m.text, Modifier.padding(10.dp).widthIn(max = 280.dp),
                                color = if (me) Color.White else Color.Black, fontSize = 16.sp)
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = input, onValueChange = { input = it }, modifier = Modifier.weight(1f),
                    placeholder = { Text("తెలుగులో టైప్ చేయండి…") }, maxLines = 3
                )
                Spacer(Modifier.width(6.dp))
                Button(enabled = !busy, onClick = {
                    if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                        startListening() else permLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }) { Text("🎤") }
                Spacer(Modifier.width(4.dp))
                Button(enabled = !busy && input.isNotBlank(), onClick = { send(input); input = "" }) { Text("➤") }
            }
        }
    }
}
