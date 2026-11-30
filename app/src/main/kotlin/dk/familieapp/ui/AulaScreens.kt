package dk.familieapp.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import dk.familieapp.data.Aula
import dk.familieapp.data.AulaItem
import dk.familieapp.data.AulaReminder
import dk.familieapp.data.AulaToCalendar
import dk.familieapp.data.ClaudeReminders
import dk.familieapp.data.Dates
import dk.familieapp.data.DeviceCalendar
import dk.familieapp.data.DeviceCalendarRepo
import dk.familieapp.data.ROLE_PARENT
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

private val Warn = Color(0xFFC8641B)

private val calendarPermissionsForAula = arrayOf(
    android.Manifest.permission.READ_CALENDAR,
    android.Manifest.permission.WRITE_CALENDAR,
)

private fun kindLabel(kind: String) = when (kind) {
    "besked" -> "Besked"
    "opslag" -> "Opslag"
    "ugeplan" -> "Ugeplan"
    "medbring" -> "Medbring"
    "frist" -> "Frist"
    "arrangement" -> "Arrangement"
    else -> "Husk"
}

private fun whenLabel(millis: Long): String {
    if (millis <= 0) return "aldrig"
    val time = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault())
    val date = time.toLocalDate()
    val day = if (date == LocalDate.now()) "i dag" else Dates.short(date)
    return "$day kl. %02d.%02d".format(time.hour, time.minute)
}

private fun itemTime(item: AulaItem): String =
    runCatching { LocalDateTime.parse(item.time) }.getOrNull()?.let {
        Dates.short(it.toLocalDate()) + if (it.hour != 0 || it.minute != 0) " kl. %02d.%02d".format(it.hour, it.minute) else ""
    }.orEmpty()

/** Overblik over Aula: huskeliste fra Claude, Aula-kalenderen og de hentede tekster. Kun for forældre. */
@Composable
fun AulaScreen(vm: AppViewModel, nav: NavController) {
    val context = LocalContext.current
    val me by vm.me.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val aula = vm.aula
    val snapshot = aula.snapshot
    val repo = remember { DeviceCalendarRepo(context.applicationContext) }

    if (me?.role != ROLE_PARENT) {
        Column(Modifier.fillMaxSize()) {
            BackBar("Tilbage", onBack = { nav.popBackStack() })
            Text("Aula-overblikket er kun for forældre.", Modifier.padding(20.dp), color = Muted)
        }
        return
    }

    var calendars by remember { mutableStateOf(emptyList<DeviceCalendar>()) }
    var granted by remember { mutableStateOf(repo.hasReadPermission()) }
    var choosing by remember { mutableStateOf(false) }
    var showHandled by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf("") }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = repo.hasReadPermission()
    }
    LaunchedEffect(granted) { if (granted) calendars = repo.calendars() }

    val appEvents by vm.appEvents.collectAsStateWithLifecycle()

    /** Gemmer i familieappens egen kalender, ikke i Google. Ligger den der allerede, sker der ikke noget. */
    fun addToCalendar(reminder: AulaReminder) {
        if (!AulaToCalendar.fits(reminder)) return
        if (!AulaToCalendar.isDuplicate(reminder, appEvents)) {
            vm.saveAppEvent(AulaToCalendar.toEvent(reminder, snapshot.items.firstOrNull { it.id == reminder.sourceId }?.title))
            context.toast("Gemt i familieappens kalender")
        } else {
            context.toast("Ligger allerede i kalenderen")
        }
        aula.markHandled(reminder)
    }

    /** Gemmer alle ting med dato, som ikke allerede ligger i kalenderen. */
    fun addAllToCalendar() {
        val candidates = snapshot.reminders.filter { AulaToCalendar.fits(it) }
        val toAdd = AulaToCalendar.toAdd(candidates, appEvents)
        toAdd.forEach { r ->
            vm.saveAppEvent(AulaToCalendar.toEvent(r, snapshot.items.firstOrNull { it.id == r.sourceId }?.title))
        }
        candidates.forEach { aula.markHandled(it) }
        val skipped = candidates.size - toAdd.size
        context.toast(
            when {
                candidates.isEmpty() -> "Ingen ting med dato at gemme"
                toAdd.isEmpty() -> "Alt ligger allerede i kalenderen"
                skipped > 0 -> "${toAdd.size} gemt i kalenderen, $skipped lå der allerede"
                else -> "${toAdd.size} gemt i kalenderen"
            },
        )
    }

    val open = snapshot.reminders.filter { it.id !in snapshot.handled }
    val handled = snapshot.reminders.filter { it.id in snapshot.handled }

    Column(Modifier.fillMaxSize()) {
        BackBar("Tilbage", onBack = { nav.popBackStack() })
        LazyColumn(
            Modifier.weight(1f),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Text("Aula", fontSize = 30.sp, fontWeight = FontWeight.Bold)
                Text("Kun på denne telefon og kun for forældre", fontSize = 13.sp, color = Muted)
            }

            // ---- Forbindelse ----
            item {
                WhiteCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!aula.loggedIn) {
                            Text("Ikke logget ind", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Text(
                                "Log ind med MitID som forælder. Appen henter beskeder, opslag og ugeplaner fra den " +
                                    "seneste måned og gemmer dem kun på denne telefon. Din adgangskode gemmes ikke.",
                                fontSize = 14.sp,
                                lineHeight = 19.sp,
                            )
                            YellowButton("Log ind med MitID", onClick = { nav.navigate("aulaLogin") })
                        } else {
                            val counts = snapshot.items.groupingBy { it.kind }.eachCount()
                            Text("Forbundet til Aula", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Text(
                                "Hentet ${whenLabel(snapshot.fetchedAt)} · ${counts["besked"] ?: 0} beskeder, " +
                                    "${counts["opslag"] ?: 0} opslag, ${counts["ugeplan"] ?: 0} ugeplaner",
                                fontSize = 14.sp,
                                color = Muted,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Button(onClick = { aula.fetch() }, enabled = !aula.loading) {
                                    if (aula.loading) {
                                        CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
                                    } else {
                                        Text("Hent nyt fra Aula", fontWeight = FontWeight.Bold)
                                    }
                                }
                                TextButton(onClick = { aula.logout() }) { Text("Log ud") }
                            }
                        }
                        aula.error?.let { Text(it, fontSize = 14.sp, color = Warn) }
                    }
                }
            }

            // ---- Huskeliste fra Claude ----
            item { SectionLabel("Det skal vi huske") }
            item {
                WhiteCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (aula.claudeKey.isBlank()) {
                            ClaudeKeySetup(onSave = { aula.saveClaudeKey(it) })
                        } else {
                            Text(
                                if (snapshot.remindersAt > 0) "Claude læste Aula ${whenLabel(snapshot.remindersAt)}"
                                else "Claude læser de hentede tekster og finder datoer og ting at huske.",
                                fontSize = 14.sp,
                                color = Muted,
                            )
                            Button(
                                onClick = { aula.askClaude() },
                                enabled = !aula.claudeLoading && snapshot.items.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                if (aula.claudeLoading) {
                                    CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
                                    Spacer(Modifier.width(10.dp))
                                    Text("Claude læser …")
                                } else {
                                    Text("Find det, vi skal huske", fontWeight = FontWeight.Bold)
                                }
                            }
                            if (snapshot.items.isEmpty()) {
                                Text("Hent først fra Aula.", fontSize = 13.sp, color = Muted)
                            }
                            aula.claudeError?.let { Text(it, fontSize = 14.sp, color = Warn) }
                            val dated = snapshot.reminders.filter { AulaToCalendar.fits(it) }
                            if (dated.isNotEmpty()) {
                                val missing = AulaToCalendar.toAdd(dated, appEvents).size
                                OutlinedButton(
                                    onClick = { addAllToCalendar() },
                                    enabled = missing > 0,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        if (missing > 0) "Gem alle i kalenderen ($missing)" else "Alt med dato ligger i kalenderen",
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (aula.claudeKey.isNotBlank()) {
                var lastDate: String? = null
                open.forEach { reminder ->
                    if (reminder.date != lastDate) {
                        lastDate = reminder.date
                        val label = runCatching { LocalDate.parse(reminder.date) }.getOrNull()?.let { d ->
                            (if (d == LocalDate.now()) "I dag · " else if (d == LocalDate.now().plusDays(1)) "I morgen · " else "") + Dates.long(d)
                        } ?: "Uden dato"
                        item(key = "date-${reminder.date}") { SectionLabel(label) }
                    }
                    item(key = "rem-${reminder.id}") {
                        ReminderCard(
                            reminder = reminder,
                            source = snapshot.items.firstOrNull { it.id == reminder.sourceId },
                            canAdd = reminder.date.isNotBlank(),
                            onAdd = { addToCalendar(reminder) },
                            onHide = { aula.markHandled(reminder) },
                            onShowSource = { expanded = reminder.sourceId },
                        )
                    }
                }
                if (snapshot.remindersAt > 0 && open.isEmpty()) {
                    item { Text("Intet at huske lige nu.", color = Muted) }
                }
                if (handled.isNotEmpty()) {
                    item {
                        TextButton(onClick = { showHandled = !showHandled }) {
                            Text((if (showHandled) "Skjul" else "Vis") + " klarede (${handled.size})")
                        }
                    }
                    if (showHandled) {
                        items(handled, key = { "done-" + it.id }) { reminder ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    listOf(reminder.date, reminder.title).filter { it.isNotBlank() }.joinToString(" · "),
                                    Modifier.weight(1f),
                                    fontSize = 14.sp,
                                    color = Muted,
                                )
                                TextButton(onClick = { aula.unmarkHandled(reminder) }) { Text("Fortryd") }
                            }
                        }
                    }
                }
                item {
                    TextButton(onClick = { aula.saveClaudeKey("") }) { Text("Skift API-nøgle til Claude", fontSize = 13.sp) }
                }
            }

            // ---- Aula-kalender ----
            item { SectionLabel("Aula-kalender") }
            item {
                WhiteCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (snapshot.calendarKey.isBlank()) {
                            Text(
                                "I Aula: gå til Kalender → Synkronisering, giv samtykke og kopiér linket. " +
                                    "I Google Kalender på computeren: Andre kalendere → + → Fra webadresse, og indsæt linket. " +
                                    "Slå derefter kalenderen til under synkronisering i Google Kalender-appen på telefonen.",
                                fontSize = 14.sp,
                                lineHeight = 19.sp,
                            )
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(snapshot.calendarName, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        if (snapshot.calendarOn) "Vises i kalenderen" else "Skjult i kalenderen",
                                        fontSize = 13.sp,
                                        color = Muted,
                                    )
                                }
                                Switch(checked = snapshot.calendarOn, onCheckedChange = { aula.setCalendarOn(it) })
                            }
                        }
                        OutlinedButton(onClick = {
                            if (!granted) permissionLauncher.launch(calendarPermissionsForAula) else choosing = true
                        }) {
                            Text(if (snapshot.calendarKey.isBlank()) "Vælg Aula-kalender" else "Vælg en anden kalender")
                        }
                    }
                }
            }

            // ---- Hentede tekster ----
            if (snapshot.items.isNotEmpty()) {
                item { SectionLabel("Fra Aula") }
                items(snapshot.items, key = { "item-" + it.id }) { item ->
                    AulaItemCard(
                        item = item,
                        expanded = expanded == item.id,
                        onToggle = { expanded = if (expanded == item.id) "" else item.id },
                        onOpen = {
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.url))) }
                        },
                    )
                }
            }
        }
    }

    if (choosing) {
        CalendarChooser(
            calendars = calendars,
            currentKey = snapshot.calendarKey,
            title = "Aula-kalender",
            intro = "Vælg den kalender, du har abonneret på fra Aula i Google Kalender. Den vises kun på denne telefon.",
            onPick = { calendar ->
                aula.setCalendar(calendar.key, calendar.name)
                choosing = false
            },
            onDismiss = { choosing = false },
        )
    }
}

@Composable
private fun ClaudeKeySetup(onSave: (String) -> Unit) {
    val context = LocalContext.current
    var key by rememberSaveable { mutableStateOf("") }
    Text("Lad Claude læse med", fontSize = 17.sp, fontWeight = FontWeight.Bold)
    Text(
        "Claude kan læse de hentede tekster og finde datoer og ting at huske, fx guf til en fest. " +
            "Teksterne fra Aula sendes til Anthropic, som laver Claude, hver gang du trykker. " +
            "Det kræver en API-nøgle fra platform.claude.com, og der betales efter forbrug " +
            "(typisk under en krone pr. gennemgang med ${ClaudeReminders.MODEL}).",
        fontSize = 14.sp,
        lineHeight = 19.sp,
    )
    TextButton(onClick = {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://platform.claude.com/settings/keys"))) }
    }, contentPadding = PaddingValues(0.dp)) {
        Text("Opret en nøgle på platform.claude.com", fontWeight = FontWeight.Bold)
    }
    OutlinedTextField(
        value = key,
        onValueChange = { key = it.trim() },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("API-nøgle (sk-ant-…)") },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
    )
    Text("Nøglen gemmes kun på denne telefon.", fontSize = 12.sp, color = Muted)
    YellowButton("Gem nøgle", onClick = { onSave(key) }, enabled = key.startsWith("sk-"))
}

@Composable
private fun ReminderCard(
    reminder: AulaReminder,
    source: AulaItem?,
    canAdd: Boolean,
    onAdd: () -> Unit,
    onHide: () -> Unit,
    onShowSource: () -> Unit,
) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = Color.White) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(reminder.title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            if (reminder.details.isNotBlank()) {
                Text(reminder.details, fontSize = 14.sp, lineHeight = 19.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Pill(kindLabel(reminder.kind), if (reminder.kind == "medbring" || reminder.kind == "frist") Yellow else Mint)
                if (reminder.child.isNotBlank()) Pill(reminder.child)
                if (reminder.time.isNotBlank()) Pill("kl. " + reminder.time.replace(':', '.'))
            }
            if (source != null) {
                Text(
                    "Fra: ${source.title}",
                    Modifier.clickable { onShowSource() },
                    fontSize = 13.sp,
                    color = Green,
                )
            }
            Row {
                if (canAdd) TextButton(onClick = onAdd) { Text("Gem i kalenderen", fontWeight = FontWeight.Bold) }
                TextButton(onClick = onHide) { Text(if (canAdd) "Skjul" else "Klaret") }
            }
        }
    }
}

@Composable
private fun AulaItemCard(item: AulaItem, expanded: Boolean, onToggle: () -> Unit, onOpen: () -> Unit) {
    Surface(Modifier.fillMaxWidth().clickable { onToggle() }, shape = RoundedCornerShape(18.dp), color = Color.White) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Pill(kindLabel(item.kind), if (item.unread) Yellow else Mint)
                item.children.forEach { Pill(it) }
                Spacer(Modifier.weight(1f))
                Text(itemTime(item), fontSize = 12.sp, color = Muted)
            }
            Text(item.title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            if (item.from.isNotBlank()) Text(item.from, fontSize = 13.sp, color = Muted)
            Text(
                item.text,
                fontSize = 14.sp,
                lineHeight = 19.sp,
                maxLines = if (expanded) Int.MAX_VALUE else 3,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            if (expanded && item.url.isNotBlank()) {
                TextButton(onClick = onOpen, contentPadding = PaddingValues(0.dp)) {
                    Text("Åbn i Aula", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

/**
 * Åbner [uri] i en anden app, hvis det er et link til en app (fx MitID-appen) og ikke en
 * almindelig webside. Giver true, hvis en app tog over. Aulas egne adresser bliver i appen,
 * så Aulas app (hvis den er installeret) ikke overtager login.
 */
private fun openInOtherApp(context: android.content.Context, uri: Uri): Boolean {
    val scheme = uri.scheme.orEmpty()
    val host = uri.host.orEmpty()
    if (scheme == "http" || scheme == "https") {
        // Selve login-siderne (Aula, UniLogin, MitID-mægleren) skal altid blive i appen.
        val loginPage = listOf("aula.dk", "unilogin.dk", "stil.dk").any { host == it || host.endsWith(".$it") } ||
            host.contains("broker") || host.startsWith("nemlog-in")
        if (loginPage) return false
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            // Kun hvis en app (ikke en browser) kan åbne linket, fx MitID-appens app-skift.
            return runCatching {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER))
                true
            }.getOrDefault(false)
        }
        val mitidSwitch = host.endsWith("mitid.dk") && uri.toString().contains("appswitch", ignoreCase = true)
        if (!mitidSwitch) return false
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }
    // mitid://, intent:// og lignende.
    runCatching {
        val intent = if (scheme == "intent") Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME) else Intent(Intent.ACTION_VIEW, uri)
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    return true
}

/**
 * Aulas egen login-side med MitID i et WebView. Når Aula sender videre til appens
 * adresse, tages koden ud og byttes til nøgler. Adgangskoden ser appen aldrig.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun AulaLoginScreen(vm: AppViewModel, nav: NavController) {
    val context = LocalContext.current
    val aula = vm.aula
    val login = remember { Aula.newLogin().also { aula.pendingLogin = it } }
    var finishing by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    var desktop by rememberSaveable { mutableStateOf(false) }

    fun finish(url: String) {
        if (finishing) return
        finishing = true
        aula.finishLogin(url) { ok ->
            context.toast(if (ok) "Logget ind på Aula" else (aula.error ?: "Login mislykkedes"))
            nav.popBackStack()
        }
    }

    Column(Modifier.fillMaxSize()) {
        BackBar("Annullér", onBack = {
            aula.pendingLogin = null
            nav.popBackStack()
        })
        Text(
            if (finishing) "Henter fra Aula …" else "Log ind som forælder med MitID. Når MitID-appen åbner, så swipe for at godkende, og vend tilbage hertil.",
            Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
            fontSize = 14.sp,
            color = Muted,
        )
        if (progress in 1..99 || finishing) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (!finishing) {
            // Telefon-visning (standard): MitID-appen åbnes, og man swiper.
            // Computer-visning er reserven: MitID viser en QR-kode eller sender en besked.
            key(desktop) {
                AndroidView(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    factory = { ctx ->
                        CookieManager.getInstance().setAcceptCookie(true)
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.userAgentString = if (desktop) Aula.DESKTOP_USER_AGENT else Aula.mobileUserAgent(settings.userAgentString)
                            if (desktop) {
                                settings.useWideViewPort = true
                                settings.loadWithOverviewMode = true
                                settings.setSupportZoom(true)
                                settings.builtInZoomControls = true
                                settings.displayZoomControls = false
                            }
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            webChromeClient = object : android.webkit.WebChromeClient() {
                                override fun onProgressChanged(view: WebView, newProgress: Int) {
                                    progress = newProgress
                                }
                            }
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                    val url = request.url.toString()
                                    if (Aula.isRedirect(url)) {
                                        finish(url)
                                        return true
                                    }
                                    return openInOtherApp(ctx, request.url)
                                }

                                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                                    if (Aula.isRedirect(url)) {
                                        view.stopLoading()
                                        finish(url)
                                    }
                                }
                            }
                            loadUrl(login.url)
                        }
                    },
                )
            }
            TextButton(
                onClick = { desktop = !desktop },
                modifier = Modifier.padding(horizontal = 12.dp),
            ) {
                Text(
                    if (desktop) "Tilbage til telefon-visning (swipe i MitID-appen)"
                    else "Åbner MitID-appen ikke? Prøv computer-visning",
                    fontSize = 13.sp,
                )
            }
        }
    }
}
