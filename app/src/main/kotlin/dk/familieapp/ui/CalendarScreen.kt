@file:OptIn(ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)

package dk.familieapp.ui

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.CalendarViewMonth
import androidx.compose.material.icons.filled.CalendarViewWeek
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.School
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dk.familieapp.data.AppCalendar
import dk.familieapp.data.AulaToCalendar
import dk.familieapp.data.CalendarEvent
import dk.familieapp.data.CalendarMath
import dk.familieapp.data.CalendarMirror
import dk.familieapp.data.CalendarRequest
import dk.familieapp.data.Dates
import dk.familieapp.data.DeviceCalendar
import dk.familieapp.data.DeviceCalendarRepo
import dk.familieapp.data.EventWho
import dk.familieapp.data.Profile
import dk.familieapp.data.ROLE_PARENT
import dk.familieapp.data.Repeat
import dk.familieapp.data.onDate
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** Et punkt på dagens liste. [sort] er minutter efter midnat, -1 for heldags. */
private class Entry(val key: String, val sort: Int, val content: @Composable () -> Unit)

private val calendarPermissions = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)

private fun pickDate(context: Context, initial: LocalDate, onPick: (LocalDate) -> Unit) {
    DatePickerDialog(
        context,
        { _, year, month, day -> onPick(LocalDate.of(year, month + 1, day)) },
        initial.year,
        initial.monthValue - 1,
        initial.dayOfMonth,
    ).show()
}

@Composable
fun CalendarScreen(vm: AppViewModel, nav: androidx.navigation.NavController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repo = remember { DeviceCalendarRepo(context.applicationContext) }
    val settings by vm.settings.collectAsStateWithLifecycle()
    val me by vm.me.collectAsStateWithLifecycle()
    val mirror by vm.calendarMirror.collectAsStateWithLifecycle()
    val syncInfo by vm.calendarSync.collectAsStateWithLifecycle()
    val requests by vm.calendarRequests.collectAsStateWithLifecycle()
    val profiles by vm.profiles.collectAsStateWithLifecycle()
    val isParent = me?.role == ROLE_PARENT
    val familyKey = settings?.calendarKey.orEmpty()
    val familyName = settings?.calendarName.orEmpty()
    val zone = remember { ZoneId.systemDefault() }

    var granted by remember { mutableStateOf(repo.hasReadPermission()) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = repo.hasReadPermission()
    }

    val today = LocalDate.now()
    // Ugevisning er standard, hver gang fanen åbnes.
    var monthView by rememberSaveable { mutableStateOf(false) }
    var selectedIso by rememberSaveable { mutableStateOf(today.toString()) }
    val selected = LocalDate.parse(selectedIso)
    val weekStart = Dates.weekStart(selected)
    val monthStart = selected.withDayOfMonth(1)
    val gridStart = Dates.weekStart(monthStart)
    val gridEnd = Dates.weekStart(monthStart.plusMonths(1).minusDays(1)).plusDays(6)
    val rangeStart = if (monthView) gridStart else weekStart
    val rangeEnd = if (monthView) gridEnd else weekStart.plusDays(6)

    var allCalendars by remember { mutableStateOf(emptyList<DeviceCalendar>()) }
    var familyCalendar by remember { mutableStateOf<DeviceCalendar?>(null) }
    var localEvents by remember { mutableStateOf(emptyList<CalendarEvent>()) }
    var loaded by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var choosing by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf(false) }
    var openEvent by remember { mutableStateOf<CalendarEvent?>(null) }
    // Børnenes skemaer fra Aula: op til to kalendere, valgt for hele familien, vist for forældre.
    // Har telefonen ikke selv kalenderen, vises en kopi fra en anden forælders telefon.
    val aula = vm.aula
    LaunchedEffect(settings, isParent) { vm.migrateAulaSchedules() }
    val schedules = if (isParent) vm.aulaSchedules(settings) else emptyList()
    val shownSchedules = schedules.filter { it.on }
    var scheduleLocal by remember { mutableStateOf(emptyMap<String, List<CalendarEvent>>()) }
    val scheduleMirrors = shownSchedules.associate { choice ->
        choice.key to vm.aulaScheduleMirror(choice.key).collectAsStateWithLifecycle().value
    }
    var aulaChoosing by remember { mutableStateOf(false) }
    var openAula by remember { mutableStateOf<CalendarEvent?>(null) }
    // Aula-huskelistens Google-kalender: alle ser den. Telefoner uden kalenderen læser en kopi.
    val reminderKey = settings?.aulaReminderKey.orEmpty()
    val reminderMirror by vm.aulaReminderMirror.collectAsStateWithLifecycle()
    var reminderLocal by remember { mutableStateOf<DeviceCalendar?>(null) }
    var reminderLocalEvents by remember { mutableStateOf(emptyList<CalendarEvent>()) }
    var openReminder by remember { mutableStateOf<CalendarEvent?>(null) }
    // Ugeplaner fra Aula (gemt i appens data).
    val weekplans by vm.weekplans.collectAsStateWithLifecycle()
    // Hvad der vises, vælges i panelet bag knappen øverst. Huskes på telefonen.
    val viewPrefs = remember { CalendarViewPrefs(context) }
    var showFamily by remember { mutableStateOf(viewPrefs.get("family")) }
    var showReminders by remember { mutableStateOf(viewPrefs.get("reminders")) }
    var panelOpen by remember { mutableStateOf(false) }
    var expandedSchedules by remember { mutableStateOf(emptySet<String>()) }
    var openWeekplan by remember { mutableStateOf<dk.familieapp.data.Weekplan?>(null) }
    // Hent nyt fra Aula i baggrunden, hvis det er længe siden.
    LaunchedEffect(isParent) { if (isParent) aula.fetchIfOld() }
    // Familieappens egen kalender: kun i appen, ikke i Google. Hele familien ser den, kun forældre kan slette.
    val appEvents by vm.appEvents.collectAsStateWithLifecycle()
    var openApp by remember { mutableStateOf<dk.familieapp.data.AppEvent?>(null) }

    // Hent igen, når man kommer tilbage fra kalenderappen.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        granted = repo.hasReadPermission()
        refresh += 1
    }
    LaunchedEffect(granted, rangeStart, rangeEnd, familyKey, refresh, shownSchedules, reminderKey) {
        if (granted) {
            allCalendars = repo.calendars()
            val found = repo.findCalendar(familyKey, allCalendars)
            familyCalendar = found
            localEvents = found?.let { repo.events(rangeStart, rangeEnd, it.id) }.orEmpty()
            // Telefonen har kalenderen: opdatér kopien, som børnenes enheder læser.
            if (found != null) vm.syncCalendar()
        } else {
            familyCalendar = null
        }
        scheduleLocal = if (granted) {
            shownSchedules.mapNotNull { choice ->
                repo.findCalendar(choice.key, allCalendars)
                    ?.takeIf { it.key != familyKey }
                    ?.let { choice.key to repo.events(rangeStart, rangeEnd, it.id) }
            }.toMap()
        } else {
            emptyMap()
        }
        if (isParent && shownSchedules.isNotEmpty()) vm.syncCalendar()
        reminderLocal = if (granted && reminderKey.isNotBlank()) repo.findCalendar(reminderKey, allCalendars) else null
        reminderLocalEvents = reminderLocal?.let { repo.events(rangeStart, rangeEnd, it.id) }.orEmpty()
        loaded = true
    }

    // Har telefonen ikke selv kalenderen, vises kopien fra forældrenes telefon.
    val local = familyCalendar
    val events = if (local != null) localEvents else CalendarMirror.eventsBetween(mirror, rangeStart, rangeEnd, zone)
    val readsCopy = local == null && familyKey.isNotBlank()
    // Telefonen kan selv skrive i kalenderen. Ellers sendes ændringer til en forælders telefon.
    val writesDirectly = local?.canWrite == true
    val canChange = writesDirectly || readsCopy

    fun move(step: Long) {
        selectedIso = (if (monthView) selected.plusMonths(step) else selected.plusWeeks(step)).toString()
    }

    fun show(event: CalendarEvent) {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setData(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, event.eventId))
                    .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, event.begin)
                    .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, event.end)
            )
        }.onFailure { context.toast("Der er ingen kalenderapp på telefonen") }
    }

    fun startCreating() {
        val calendar = familyCalendar
        when {
            calendar == null -> if (readsCopy) creating = true
            !calendar.canWrite -> creating = true
            !repo.hasWritePermission() -> permissionLauncher.launch(calendarPermissions)
            else -> creating = true
        }
    }

    /** Ændrer i familiekalenderen og opdaterer visningen og kopien bagefter. */
    fun change(success: String, failure: String, action: suspend () -> Boolean) {
        if (!repo.hasWritePermission()) {
            permissionLauncher.launch(calendarPermissions)
            context.toast("Giv appen adgang til kalenderen, og prøv igen")
            return
        }
        scope.launch {
            val ok = action()
            context.toast(if (ok) success else failure)
            refresh += 1
            vm.syncCalendar(force = true)
        }
    }

    /** Udfører ændringen direkte, eller sender den videre, hvis telefonen ikke har kalenderen. */
    fun act(success: String, failure: String, request: CalendarRequest, direct: suspend () -> Boolean) {
        if (writesDirectly) {
            change(success, failure, direct)
        } else {
            vm.requestCalendarChange(request)
            context.toast("Sendt. Ændringen kommer i kalenderen, når en forælders telefon har opdateret den.")
        }
    }

    val monthName = Dates.months[selected.monthValue - 1].replaceFirstChar { it.uppercase() }
    val dayEvents = events.filter { it.isOn(selected) }
    val scheduleEvents = shownSchedules.associate { choice ->
        choice.key to (scheduleLocal[choice.key]
            ?: CalendarMirror.eventsBetween(scheduleMirrors[choice.key].orEmpty(), rangeStart, rangeEnd, zone))
    }
    val shownAula = shownSchedules.flatMap { scheduleEvents[it.key].orEmpty() }
    val reminderEvents = when {
        reminderKey.isBlank() -> emptyList()
        reminderLocal != null -> reminderLocalEvents
        else -> CalendarMirror.eventsBetween(reminderMirror, rangeStart, rangeEnd, zone)
    }
    val dayReminders = reminderEvents.filter { it.isOn(selected) }
    val weekPlans = AulaToCalendar.weekplansFor(weekplans, selected)
    // Viser vi en anden uge eller måned end den med i dag?
    val awayFromToday = if (monthView) monthStart != today.withDayOfMonth(1) else weekStart != Dates.weekStart(today)
    val shownApp = appEvents.mapNotNull { AppCalendar.asEvent(it, zone) }
    val dayApp = appEvents.filter { it.date == selected.toString() }.sortedBy { it.time }

    // Dagens punkter i én liste efter tidspunkt. Kilden ses på farvestregen og et lille ikon.
    val entries = buildList {
        if (showFamily) dayEvents.forEach { event ->
            add(Entry("fam-${event.eventId}-${event.begin}", CalendarMath.minutesOn(event, selected, zone)) {
                AgendaRow(
                    color = Color(event.color or 0xFF000000.toInt()),
                    title = event.title,
                    detail = listOf(
                        CalendarMath.timeLabel(event, selected, zone),
                        event.location,
                        if (event.recurring) "fast" else "",
                    ).filter { it.isNotBlank() }.joinToString(" · "),
                    onClick = { openEvent = event },
                    who = EventWho.parse(event.description),
                    profiles = profiles.orEmpty(),
                )
            })
        }
        if (showReminders) {
            dayReminders.forEach { event ->
                add(Entry("rem-${event.eventId}-${event.begin}", CalendarMath.minutesOn(event, selected, zone)) {
                    AgendaRow(
                        color = Color(event.color or 0xFF000000.toInt()),
                        title = event.title,
                        detail = CalendarMath.timeLabel(event, selected, zone),
                        onClick = { openReminder = event },
                        who = EventWho.parse(event.description),
                        profiles = profiles.orEmpty(),
                        icon = Icons.Outlined.School,
                    )
                })
            }
            dayApp.forEach { event ->
                val minutes = runCatching { LocalTime.parse(event.time) }.getOrNull()?.let { it.hour * 60 + it.minute } ?: -1
                add(Entry("app-${event.id}", minutes) {
                    AgendaRow(
                        color = Color(AppCalendar.COLOR),
                        title = event.title,
                        detail = listOf(event.time.replace(':', '.').ifBlank { "Hele dagen" }, event.child)
                            .filter { it.isNotBlank() }.joinToString(" · "),
                        onClick = { openApp = event },
                        icon = Icons.Outlined.PhoneAndroid,
                    )
                })
            }
        }
        shownSchedules.forEach { choice ->
            val items = scheduleEvents[choice.key].orEmpty().filter { it.isOn(selected) }
                .sortedBy { CalendarMath.minutesOn(it, selected, zone) }
            if (items.isNotEmpty()) {
                add(Entry("schedule-${choice.key}", items.minOf { CalendarMath.minutesOn(it, selected, zone) }) {
                    ScheduleRow(
                        name = choice.name,
                        color = Color(items.first().color or 0xFF000000.toInt()),
                        summary = CalendarMath.daySummary(items, selected, zone),
                        items = items,
                        day = selected,
                        zone = zone,
                        expanded = choice.key in expandedSchedules,
                        onToggle = {
                            expandedSchedules = if (choice.key in expandedSchedules) expandedSchedules - choice.key
                            else expandedSchedules + choice.key
                        },
                        onOpen = { openAula = it },
                    )
                })
            }
        }
        if (showFamily) CalendarMirror.pendingOn(requests, selected).forEach { r ->
            add(Entry("pending-${r.id}", if (r.startMinutes < 0) -1 else r.startMinutes) {
                AgendaRow(
                    color = Muted,
                    title = r.title,
                    detail = "Venter på at blive gemt i kalenderen",
                    onClick = null,
                    who = r.who.takeIf { it.isNotEmpty() },
                    profiles = profiles.orEmpty(),
                    icon = Icons.Outlined.Schedule,
                )
            })
        }
    }.sortedBy { it.sort }

    val dots = buildList {
        if (showFamily) addAll(events)
        addAll(shownAula)
        if (showReminders) {
            addAll(shownApp)
            addAll(reminderEvents)
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            ScreenHeader(
                if (monthView) "$monthName ${selected.year}"
                else "$monthName ${selected.year} · uge ${Dates.weekNumber(weekStart)}",
                "Kalender",
            ) {
                IconButton(onClick = { monthView = !monthView }, modifier = Modifier.size(40.dp)) {
                    Icon(
                        if (monthView) Icons.Filled.CalendarViewWeek else Icons.Filled.CalendarViewMonth,
                        contentDescription = if (monthView) "Vis uge" else "Vis måned",
                    )
                }
                IconButton(onClick = { move(-1) }, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                        contentDescription = if (monthView) "Forrige måned" else "Forrige uge",
                    )
                }
                IconButton(onClick = { move(1) }, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = if (monthView) "Næste måned" else "Næste uge",
                    )
                }
                IconButton(onClick = { panelOpen = true }, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Filled.Tune, contentDescription = "Vis i kalenderen")
                }
            }

            if (!monthView) {
                WeekStrip(weekStart, selected, today, dots) { selectedIso = it.toString() }
            }

            LazyColumn(
                Modifier.weight(1f),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (monthView) {
                    item(key = "month") {
                        MonthGrid(monthStart, gridStart, gridEnd, selected, today, dots) {
                            selectedIso = it.toString()
                        }
                    }
                }
                // Kun når noget mangler. Ellers ligger kalendervalget i panelet.
                item(key = "status") {
                    when {
                        familyKey.isBlank() && isParent && !granted -> InfoCard(
                            title = "Vis familiens aftaler",
                            text = "Appen bruger en Google-kalender, som telefonen allerede synkroniserer. " +
                                "Den skal have lov til at læse og skrive i kalenderen.",
                            button = "Giv adgang til kalenderen",
                            onClick = { permissionLauncher.launch(calendarPermissions) },
                            note = "Sker der ikke noget, er adgangen afvist. Slå den til under telefonens indstillinger for appen.",
                        )
                        familyKey.isBlank() -> InfoCard(
                            title = "Ingen familiekalender endnu",
                            text = if (isParent) {
                                "Vælg den Google-kalender, hele familien skal læse fra og gemme i."
                            } else {
                                "En forælder skal vælge familiens kalender."
                            },
                            button = if (isParent) "Vælg familiekalender" else null,
                            onClick = { choosing = true },
                        )
                        local == null && syncInfo == null -> Text(
                            "Kalenderen er ikke hentet endnu. Den hentes, når en forælder med adgang " +
                                "til kalenderen åbner appen.",
                            fontSize = 14.sp,
                        )
                        local == null && isParent && loaded && granted -> InfoCard(
                            title = "Familiekalenderen mangler her",
                            text = "Telefonen viser en kopi. Del \"$familyName\" med telefonens Google-konto " +
                                "for at oprette aftaler herfra.",
                            button = "Vælg en anden kalender",
                            onClick = { choosing = true },
                        )
                        else -> {}
                    }
                }
                item(key = "day") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            SectionLabel((if (selected == today) "I dag · " else "") + Dates.long(selected))
                        }
                        // Tilbage til i dag, når man har bladret væk.
                        if (awayFromToday || selected != today) {
                            TextButton(onClick = { selectedIso = today.toString() }) {
                                Text("Gå til i dag", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
                items(entries, key = { it.key }) { it.content() }
                if ((local != null || readsCopy) && entries.isEmpty()) {
                    item(key = "empty") {
                        Text("Ingen aftaler denne dag.", Modifier.padding(vertical = 8.dp), color = Muted)
                    }
                }
                // Ugens ugeplaner fra Aula: samme uanset hvilken dag i ugen der er valgt.
                if (weekPlans.isNotEmpty()) {
                    item(key = "weekplans") {
                        WeekplanBox(Dates.weekNumber(selected), weekPlans, onOpen = { openWeekplan = it })
                    }
                }
            }
        }

        if (canChange) {
            FloatingActionButton(
                onClick = { startCreating() },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(20.dp),
                containerColor = Yellow,
                contentColor = Ink,
            ) {
                Icon(Icons.Filled.Add, contentDescription = "Ny aftale")
            }
        }
    }

    if (choosing) {
        CalendarChooser(
            calendars = allCalendars,
            currentKey = familyKey,
            onPick = { calendar ->
                vm.setFamilyCalendar(calendar.key, calendar.name)
                choosing = false
            },
            onDismiss = { choosing = false },
        )
    }

    if (creating) {
        val calendar = familyCalendar
        NewEventDialog(
            initialDate = selected,
            profiles = profiles.orEmpty(),
            onSave = { title, location, date, endDate, startTime, endTime, who, repeat ->
                creating = false
                act(
                    success = if (repeat != null) "Den faste aftale er gemt i $familyName" else "Aftalen er gemt i $familyName",
                    failure = "Aftalen kunne ikke gemmes",
                    request = CalendarRequest(
                        op = "create",
                        title = title,
                        location = location,
                        date = date.toString(),
                        endDate = endDate.toString(),
                        startMinutes = startTime?.let { it.hour * 60 + it.minute } ?: -1,
                        endMinutes = endTime?.let { it.hour * 60 + it.minute } ?: -1,
                        who = who,
                        repeatWeekdays = repeat?.weekdays?.map { it.value }?.sorted().orEmpty(),
                        repeatInterval = repeat?.intervalWeeks ?: 1,
                        repeatUntil = repeat?.until?.toString().orEmpty(),
                    ),
                ) {
                    calendar != null && repo.insertEvent(
                        calendarId = calendar.id,
                        title = title,
                        location = location,
                        date = date,
                        start = startTime,
                        end = endTime,
                        description = EventWho.apply("", who),
                        repeat = repeat,
                        endDate = endDate,
                    )
                }
            },
            onDismiss = { creating = false },
        )
    }

    if (aulaChoosing) {
        CalendarChooser(
            calendars = allCalendars.filter { c -> schedules.none { it.key == c.key } && c.key != familyKey },
            currentKey = "",
            title = "Skemakalender fra Aula",
            intro = "Vælg den kalender, du har abonneret på fra Aula i Google Kalender. Den vises kun på denne telefon. " +
                "Se hvordan under Aula-beskeder.",
            onPick = { calendar ->
                vm.addAulaSchedule(calendar.key, calendar.name)
                aulaChoosing = false
            },
            onDismiss = { aulaChoosing = false },
        )
    }

    if (panelOpen) {
        ModalBottomSheet(onDismissRequest = { panelOpen = false }) {
            Column(
                Modifier.padding(start = 24.dp, end = 24.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text("Vis i kalenderen", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text("Gælder kun denne telefon.", fontSize = 13.sp, color = Muted)
                Spacer(Modifier.height(8.dp))
                ToggleRow(
                    title = "Familiekalender",
                    detail = when {
                        familyKey.isBlank() -> "Ikke valgt"
                        local != null -> familyName
                        else -> "$familyName · ${syncLabel(syncInfo?.syncedAt)}"
                    },
                    checked = showFamily,
                    onChange = { showFamily = it; viewPrefs.set("family", it) },
                )
                if (reminderKey.isNotBlank() || appEvents.isNotEmpty()) {
                    ToggleRow(
                        title = "Huskeliste fra Aula",
                        detail = settings?.aulaReminderName.orEmpty(),
                        checked = showReminders,
                        onChange = { showReminders = it; viewPrefs.set("reminders", it) },
                    )
                }
                schedules.forEach { choice ->
                    ToggleRow(
                        title = choice.name,
                        detail = "Skema fra Aula",
                        checked = choice.on,
                        onChange = { aula.setCalendarOn(choice.key, it) },
                    )
                }
                if (isParent) {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    if (familyKey.isNotBlank()) {
                        TextButton(onClick = { panelOpen = false; choosing = true }) { Text("Skift familiekalender") }
                    }
                    if (schedules.size < AulaToCalendar.MAX_SCHEDULES) {
                        TextButton(onClick = {
                            panelOpen = false
                            if (!granted) permissionLauncher.launch(calendarPermissions) else aulaChoosing = true
                        }) { Text("Tilføj skema fra Aula") }
                    }
                    if (!granted) {
                        TextButton(onClick = { permissionLauncher.launch(calendarPermissions) }) {
                            Text("Giv adgang til telefonens kalender")
                        }
                    }
                    TextButton(onClick = { panelOpen = false; nav.navigate("aula") }) {
                        Text("Åbn Aula-beskeder", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }

    openWeekplan?.let { plan ->
        AlertDialog(
            onDismissRequest = { openWeekplan = null },
            title = { Text(listOf(plan.child, plan.title).filter { it.isNotBlank() }.joinToString(" · ")) },
            text = {
                Column(
                    Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (plan.from.isNotBlank()) Text(plan.from, fontSize = 13.sp, color = Muted)
                    Text(weekplanText(plan.text), fontSize = 14.sp, lineHeight = 20.sp)
                }
            },
            confirmButton = { TextButton(onClick = { openWeekplan = null }) { Text("Luk") } },
        )
    }

    openReminder?.let { event ->
        val canDelete = isParent && reminderLocal?.canWrite == true
        AlertDialog(
            onDismissRequest = { openReminder = null },
            title = { Text(event.title) },
            text = {
                Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        listOf(Dates.long(event.firstDay), CalendarMath.timeLabel(event, event.firstDay, zone))
                            .filter { it.isNotBlank() }.joinToString(" · "),
                        fontSize = 14.sp,
                        color = Muted,
                    )
                    val text = EventWho.strip(event.description).lines()
                        .filterNot { it.trim().startsWith("Aula-ref:") }.joinToString("\n").trim()
                    if (text.isNotBlank()) Text(text, fontSize = 14.sp, lineHeight = 19.sp)
                    EventWho.parse(event.description)?.let { Text("Gælder: ${it.joinToString(", ")}", fontSize = 13.sp, color = Muted) }
                }
            },
            confirmButton = { TextButton(onClick = { openReminder = null }) { Text("Luk") } },
            dismissButton = {
                Row {
                    if (reminderLocal != null) {
                        TextButton(onClick = {
                            openReminder = null
                            show(event)
                        }) { Text("Åbn") }
                    }
                    if (canDelete) {
                        TextButton(onClick = {
                            openReminder = null
                            scope.launch {
                                val ok = repo.deleteEvent(event.eventId)
                                context.toast(if (ok) "Slettet" else "Kunne ikke slette")
                                refresh += 1
                                vm.syncCalendar(force = true)
                            }
                        }) { Text("Slet", color = Color(0xFFC8641B)) }
                    }
                }
            },
        )
    }

    openApp?.let { event ->
        AlertDialog(
            onDismissRequest = { openApp = null },
            title = { Text(event.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        listOf(
                            runCatching { Dates.long(LocalDate.parse(event.date)) }.getOrDefault(event.date),
                            event.time.replace(':', '.').let { if (it.isBlank()) "" else "kl. $it" },
                            event.child,
                        ).filter { it.isNotBlank() }.joinToString(" · "),
                        fontSize = 14.sp,
                        color = Muted,
                    )
                    if (event.details.isNotBlank()) Text(event.details, fontSize = 14.sp, lineHeight = 19.sp)
                    if (event.source.isNotBlank()) Text("Fra ${event.source}", fontSize = 13.sp, color = Muted)
                    Text("Gemt i familieappens kalender. Hele familien kan se den i appen, men den kommer ikke i Google Kalender.", fontSize = 12.sp, color = Muted)
                }
            },
            confirmButton = { TextButton(onClick = { openApp = null }) { Text("Luk") } },
            dismissButton = {
                if (isParent) {
                    TextButton(onClick = {
                        vm.deleteAppEvent(event)
                        openApp = null
                    }) { Text("Slet", color = Color(0xFFC8641B)) }
                }
            },
        )
    }

    openAula?.let { event ->
        AlertDialog(
            onDismissRequest = { openAula = null },
            title = { Text(event.title) },
            text = {
                Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        listOf(Dates.long(event.firstDay), CalendarMath.timeLabel(event, event.firstDay, zone), event.location)
                            .filter { it.isNotBlank() }.joinToString(" · "),
                        fontSize = 14.sp,
                        color = Muted,
                    )
                    if (event.description.isNotBlank()) {
                        Text(dk.familieapp.data.Aula.plainText(event.description.replace("\n", "<br>")), fontSize = 14.sp, lineHeight = 19.sp)
                    }
                    Text("Fra Aula. Kan kun ændres i Aula.", fontSize = 12.sp, color = Muted)
                }
            },
            confirmButton = { TextButton(onClick = { openAula = null }) { Text("Luk") } },
            dismissButton = {
                TextButton(onClick = {
                    openAula = null
                    show(event)
                }) { Text("Åbn i kalenderappen") }
            },
        )
    }

    openEvent?.let { event ->
        val base = CalendarRequest(
            title = event.title,
            eventId = event.eventId,
            begin = event.begin,
            end = event.end,
            allDay = event.allDay,
            recurring = event.recurring,
            description = event.description,
        )
        EventDialog(
            event = event,
            day = selected,
            zone = zone,
            profiles = profiles.orEmpty(),
            canEdit = canChange,
            canOpen = local != null,
            onSaveWho = { who ->
                openEvent = null
                act("Gemt i $familyName", "Aftalen kunne ikke ændres", base.copy(op = "who", who = who)) {
                    repo.updateDescription(event.eventId, EventWho.apply(event.description, who))
                }
            },
            onMove = { newDate ->
                openEvent = null
                act("Flyttet til ${Dates.long(newDate)}", "Aftalen kunne ikke flyttes", base.copy(op = "move", newDate = newDate.toString())) {
                    repo.moveEvent(event, newDate)
                }
            },
            onCancelOnce = {
                openEvent = null
                act("Aflyst ${Dates.long(event.firstDay)}", "Aftalen kunne ikke aflyses", base.copy(op = "cancel")) {
                    repo.cancelOccurrence(event.eventId, event.begin)
                }
            },
            onCancelRange = { from, to ->
                openEvent = null
                act(
                    "Aflyst fra ${Dates.short(from)} til ${Dates.short(to)}",
                    "Ingen gange at aflyse i perioden",
                    base.copy(op = "cancelRange", from = from.toString(), to = to.toString()),
                ) {
                    repo.cancelOccurrences(event.eventId, from, to) > 0
                }
            },
            onDelete = {
                openEvent = null
                act("Aftalen er slettet", "Aftalen kunne ikke slettes", base.copy(op = "delete")) {
                    repo.deleteEvent(event.eventId)
                }
            },
            onOpen = {
                openEvent = null
                show(event)
            },
            onDismiss = { openEvent = null },
        )
    }
}

/** "opdateret i dag kl. 14.05" */
private fun syncLabel(syncedAt: Long?): String {
    if (syncedAt == null || syncedAt == 0L) return "ikke hentet endnu"
    val moment = java.time.Instant.ofEpochMilli(syncedAt).atZone(ZoneId.systemDefault())
    val day = if (moment.toLocalDate() == LocalDate.now()) "i dag" else Dates.short(moment.toLocalDate())
    return "opdateret $day kl. ${CalendarMath.clock(moment.toLocalTime())}"
}

@Composable
private fun WeekStrip(
    start: LocalDate,
    selected: LocalDate,
    today: LocalDate,
    events: List<CalendarEvent>,
    onSelect: (LocalDate) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (index in 0..6) {
            val day = start.plusDays(index.toLong())
            val isSelected = day == selected
            val hasEvents = events.any { it.isOn(day) }
            Column(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(16.dp))
                    .background(
                        when {
                            isSelected -> Green
                            day == today -> Mint
                            else -> Color.Transparent
                        }
                    )
                    .clickable { onSelect(day) }
                    .padding(vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    Dates.dayAbbr(day),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isSelected) Color(0xFFCFE5D8) else Muted,
                )
                Text(
                    "${day.dayOfMonth}",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (isSelected) Color.White else Ink,
                )
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                !hasEvents -> Color.Transparent
                                isSelected -> Yellow
                                else -> Green
                            }
                        )
                )
            }
        }
    }
}

/** Hele måneden i et gitter. Prikkerne viser, hvor mange aftaler dagen har (højst tre). */
@Composable
private fun MonthGrid(
    month: LocalDate,
    gridStart: LocalDate,
    gridEnd: LocalDate,
    selected: LocalDate,
    today: LocalDate,
    events: List<CalendarEvent>,
    onSelect: (LocalDate) -> Unit,
) {
    val weeks = ((ChronoUnit.DAYS.between(gridStart, gridEnd) + 1) / 7).toInt()
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Color.White)
            .padding(8.dp),
    ) {
        Row(Modifier.fillMaxWidth()) {
            Dates.dayShort.forEach { label ->
                Text(
                    label,
                    Modifier
                        .weight(1f)
                        .padding(vertical = 4.dp),
                    textAlign = TextAlign.Center,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Muted,
                )
            }
        }
        for (week in 0 until weeks) {
            Row(Modifier.fillMaxWidth()) {
                for (index in 0..6) {
                    val day = gridStart.plusDays(week * 7L + index)
                    val inMonth = day.month == month.month
                    val isSelected = day == selected
                    val count = events.count { it.isOn(day) }
                    Column(
                        Modifier
                            .weight(1f)
                            .height(50.dp)
                            .padding(2.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                when {
                                    isSelected -> Green
                                    day == today -> Mint
                                    else -> Color.Transparent
                                }
                            )
                            .clickable { onSelect(day) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            "${day.dayOfMonth}",
                            fontSize = 15.sp,
                            fontWeight = if (day == today || isSelected) FontWeight.Bold else FontWeight.Normal,
                            color = when {
                                isSelected -> Color.White
                                inMonth -> Ink
                                else -> Muted.copy(alpha = 0.5f)
                            },
                        )
                        Row(
                            Modifier.height(8.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            repeat(minOf(count, 3)) {
                                Box(
                                    Modifier
                                        .size(5.dp)
                                        .clip(CircleShape)
                                        .background(if (isSelected) Yellow else Green)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoCard(title: String, text: String, button: String?, onClick: () -> Unit, note: String? = null) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), color = Color.White) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(text, fontSize = 15.sp, lineHeight = 21.sp, color = Muted)
            if (button != null) YellowButton(button, onClick = onClick)
            if (note != null) Text(note, fontSize = 13.sp, color = Muted)
        }
    }
}

@Composable
private fun AgendaRow(
    color: Color,
    title: String,
    detail: String,
    onClick: (() -> Unit)?,
    who: List<String>? = null,
    profiles: List<Profile> = emptyList(),
    /** Lille ikon for hvor punktet kommer fra (Aula, madplan …). */
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    trailing: androidx.compose.ui.graphics.vector.ImageVector? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Color.White)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .height(IntrinsicSize.Min)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .width(4.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(2.dp))
                .background(color)
        )
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (icon != null) {
                    Icon(icon, contentDescription = null, Modifier.size(16.dp), tint = Muted)
                    Spacer(Modifier.width(6.dp))
                }
                Text(title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            }
            if (detail.isNotBlank()) {
                Text(detail, fontSize = 14.sp, color = Muted)
            }
        }
        WhoBadges(who, profiles, Modifier.align(Alignment.CenterVertically))
        if (trailing != null) {
            Icon(trailing, contentDescription = null, Modifier.align(Alignment.CenterVertically), tint = Muted)
        }
    }
}

@Composable
internal fun CalendarChooser(
    calendars: List<DeviceCalendar>,
    currentKey: String,
    onPick: (DeviceCalendar) -> Unit,
    onDismiss: () -> Unit,
    title: String = "Familiekalender",
    intro: String = "Kalenderen bruges af hele familien. Forældrene skal have adgang til den i Google Kalender.",
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            if (calendars.isEmpty()) {
                Text("Telefonen har ingen synkroniserede kalendere. Tjek, at Google Kalender er sat op på telefonen.")
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        intro,
                        fontSize = 14.sp,
                        color = Muted,
                    )
                    LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        items(calendars.distinctBy { it.key }, key = { it.key }) { calendar ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { onPick(calendar) }
                                    .heightIn(min = 52.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                RadioButton(selected = calendar.key == currentKey, onClick = null)
                                Column(Modifier.weight(1f)) {
                                    Text(calendar.name, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        listOfNotNull(
                                            calendar.account,
                                            "kun læseadgang".takeIf { !calendar.canWrite },
                                            "skjult i Google Kalender".takeIf { !calendar.visible },
                                            "synkroniseres ikke til telefonen".takeIf { !calendar.synced },
                                        ).joinToString(" · "),
                                        fontSize = 13.sp,
                                        color = Muted,
                                    )
                                }
                                Box(
                                    Modifier
                                        .size(12.dp)
                                        .clip(CircleShape)
                                        .background(Color(calendar.color or 0xFF000000.toInt()))
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Luk") }
        },
    )
}

@Composable
private fun NewEventDialog(
    initialDate: LocalDate,
    profiles: List<Profile>,
    onSave: (
        title: String,
        location: String,
        date: LocalDate,
        endDate: LocalDate,
        start: LocalTime?,
        end: LocalTime?,
        who: List<String>,
        repeat: Repeat?,
    ) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var title by remember { mutableStateOf("") }
    var location by remember { mutableStateOf("") }
    var date by remember { mutableStateOf(initialDate) }
    var endDate by remember { mutableStateOf(initialDate) }
    var allDay by remember { mutableStateOf(false) }
    var start by remember { mutableStateOf(LocalTime.of(17, 0)) }
    var end by remember { mutableStateOf(LocalTime.of(18, 0)) }
    var who by remember { mutableStateOf(listOf(EventWho.ALL)) }
    // 0 = ingen gentagelse, 1 = hver uge, 2 = hver 2. uge
    var repeatEvery by remember { mutableIntStateOf(0) }
    var weekdays by remember { mutableStateOf(setOf(initialDate.dayOfWeek)) }
    var until by remember { mutableStateOf<LocalDate?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Ny aftale") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Titel") },
                    keyboardOptions = SentenceCaps,
                    singleLine = true,
                )
                OutlinedButton(
                    onClick = {
                        pickDate(context, date) {
                            // Slutdatoen følger med, så aftalen beholder sin længde.
                            val extra = java.time.temporal.ChronoUnit.DAYS.between(date, endDate)
                            date = it
                            endDate = it.plusDays(maxOf(0L, extra))
                            if (repeatEvery == 0) weekdays = setOf(it.dayOfWeek)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Starter " + Dates.long(date))
                }
                OutlinedButton(
                    onClick = {
                        pickDate(context, endDate) { endDate = if (it.isBefore(date)) date else it }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (endDate == date) "Slutter samme dag" else "Slutter " + Dates.long(endDate))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Hele dagen", Modifier.weight(1f))
                    Switch(checked = allDay, onCheckedChange = { allDay = it })
                }
                if (!allDay) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                TimePickerDialog(
                                    context,
                                    { _, hour, minute ->
                                        val duration = java.time.Duration.between(start, end)
                                        start = LocalTime.of(hour, minute)
                                        end = if (duration.isNegative || duration.isZero) start.plusHours(1) else start.plus(duration)
                                    },
                                    start.hour,
                                    start.minute,
                                    true,
                                ).show()
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("Fra ${CalendarMath.clock(start)}") }
                        OutlinedButton(
                            onClick = {
                                TimePickerDialog(
                                    context,
                                    { _, hour, minute -> end = LocalTime.of(hour, minute) },
                                    end.hour,
                                    end.minute,
                                    true,
                                ).show()
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("Til ${CalendarMath.clock(end)}") }
                    }
                }

                Text("Gentag", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Muted)
                Segmented(
                    options = listOf("Nej", "Hver uge", "Hver 2. uge"),
                    selected = repeatEvery,
                    onSelect = { repeatEvery = it },
                )
                if (repeatEvery > 0) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        DayOfWeek.values().forEach { day ->
                            val on = day in weekdays
                            FilterChip(
                                selected = on,
                                onClick = {
                                    // Mindst én dag skal være valgt.
                                    weekdays = if (on && weekdays.size > 1) weekdays - day else weekdays + day
                                },
                                label = { Text(Dates.dayShort[day.value - 1]) },
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = { pickDate(context, until ?: date.plusMonths(3)) { until = it } }) {
                            Text(until?.let { "Til og med ${Dates.short(it)}" } ?: "Ingen slutdato")
                        }
                        if (until != null) {
                            TextButton(onClick = { until = null }) { Text("Fjern") }
                        }
                    }
                }

                OutlinedTextField(
                    value = location,
                    onValueChange = { location = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Sted (valgfrit)") },
                    keyboardOptions = SentenceCaps,
                    singleLine = true,
                )
                Text("Hvem", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Muted)
                WhoPicker(profiles, who) { who = it }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        title.trim(),
                        location.trim(),
                        date,
                        endDate,
                        if (allDay) null else start,
                        if (allDay) null else end,
                        who,
                        if (repeatEvery > 0) Repeat(weekdays, repeatEvery, until) else null,
                    )
                },
                enabled = title.isNotBlank(),
            ) { Text("Gem") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Annullér") }
        },
    )
}

/** Vælg hvem en aftale gælder for: Alle eller enkelte familiemedlemmer. */
@Composable
private fun WhoPicker(profiles: List<Profile>, selected: List<String>, onChange: (List<String>) -> Unit) {
    val isAll = EventWho.isAll(selected)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(
            selected = isAll,
            onClick = { onChange(if (isAll) emptyList() else listOf(EventWho.ALL)) },
            label = { Text(EventWho.ALL) },
        )
        profiles.sortedBy { it.name.lowercase() }.forEach { profile ->
            val chosen = !isAll && selected.any { it.equals(profile.name, ignoreCase = true) }
            FilterChip(
                selected = chosen,
                onClick = {
                    val people = selected.filterNot { EventWho.isAll(listOf(it)) }
                    onChange(
                        if (chosen) people.filterNot { it.equals(profile.name, ignoreCase = true) }
                        else people + profile.name
                    )
                },
                label = { Text(profile.name) },
            )
        }
    }
}

/** "Alle" eller små avatarer for dem, aftalen gælder for. */
@Composable
private fun WhoBadges(who: List<String>?, profiles: List<Profile>, modifier: Modifier = Modifier) {
    if (who.isNullOrEmpty()) return
    if (EventWho.isAll(who)) {
        Box(modifier) { Pill(EventWho.ALL) }
        return
    }
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        who.take(4).forEach { name ->
            val profile = profiles.firstOrNull { it.name.equals(name, ignoreCase = true) }
            if (profile != null) Avatar(profile, 26.dp) else Pill(name)
        }
    }
}

@Composable
private fun EventDialog(
    event: CalendarEvent,
    day: LocalDate,
    zone: ZoneId,
    profiles: List<Profile>,
    canEdit: Boolean,
    canOpen: Boolean,
    onSaveWho: (List<String>) -> Unit,
    onMove: (LocalDate) -> Unit,
    onCancelOnce: () -> Unit,
    onCancelRange: (LocalDate, LocalDate) -> Unit,
    onDelete: () -> Unit,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val initial = remember(event) { EventWho.parse(event.description).orEmpty() }
    var who by remember(event) { mutableStateOf(initial) }
    // "delete", "cancel" eller "series", mens der bedes om bekræftelse.
    var confirm by remember(event) { mutableStateOf<String?>(null) }
    var choosingRange by remember(event) { mutableStateOf(false) }
    val notes = EventWho.strip(event.description)
    val dangerColors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(event.title) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    listOf(
                        Dates.long(day).replaceFirstChar { it.uppercase() },
                        CalendarMath.timeLabel(event, day, zone),
                        event.location,
                    ).filter { it.isNotBlank() }.joinToString(" · "),
                    fontSize = 14.sp,
                    color = Muted,
                )
                if (event.recurring) {
                    Text("Fast aftale", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Green)
                }
                if (notes.isNotBlank()) Text(notes, fontSize = 15.sp)
                Text("Hvem", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Muted)
                if (canEdit) {
                    WhoPicker(profiles, who) { who = it }
                    if (event.recurring) {
                        Text("For en fast aftale gælder \"hvem\" alle gange.", fontSize = 12.sp, color = Muted)
                    }
                } else if (initial.isEmpty()) {
                    Text("Ikke angivet", fontSize = 15.sp, color = Muted)
                } else {
                    WhoBadges(initial, profiles)
                }
                if (canEdit) {
                    Text("Ændr", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Muted)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedButton(onClick = { pickDate(context, day) { onMove(it) } }) {
                            Text(if (event.recurring) "Flyt denne gang" else "Flyt til anden dato")
                        }
                        if (event.recurring) {
                            OutlinedButton(onClick = { confirm = "cancel" }) { Text("Aflys denne gang") }
                            OutlinedButton(onClick = { choosingRange = true }) { Text("Aflys i en periode") }
                            OutlinedButton(onClick = { confirm = "series" }, colors = dangerColors) {
                                Text("Slet hele serien")
                            }
                        } else {
                            OutlinedButton(onClick = { confirm = "delete" }, colors = dangerColors) { Text("Slet") }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (canEdit && who != initial) {
                TextButton(onClick = { onSaveWho(who) }) { Text("Gem") }
            } else {
                TextButton(onClick = onDismiss) { Text("Luk") }
            }
        },
        dismissButton = {
            if (canOpen) {
                TextButton(onClick = onOpen) { Text("Åbn i Google Kalender") }
            }
        },
    )

    confirm?.let { kind ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = {
                Text(
                    when (kind) {
                        "cancel" -> "Aflys ${Dates.long(day)}?"
                        "series" -> "Slet hele serien?"
                        else -> "Slet aftalen?"
                    }
                )
            },
            text = {
                Text(
                    when (kind) {
                        "cancel" -> "Kun denne gang aflyses. De andre gange står stadig i kalenderen."
                        "series" -> "Alle gange af \"${event.title}\" slettes fra familiekalenderen."
                        else -> "\"${event.title}\" slettes fra familiekalenderen."
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    if (kind == "cancel") onCancelOnce() else onDelete()
                }) { Text(if (kind == "cancel") "Aflys" else "Slet") }
            },
            dismissButton = {
                TextButton(onClick = { confirm = null }) { Text("Annullér") }
            },
        )
    }

    if (choosingRange) {
        CancelRangeDialog(
            initialFrom = day,
            onConfirm = { from, to ->
                choosingRange = false
                onCancelRange(from, to)
            },
            onDismiss = { choosingRange = false },
        )
    }
}

/** Aflys alle gange af en fast aftale i en periode, fx en ferie. */
@Composable
private fun CancelRangeDialog(
    initialFrom: LocalDate,
    onConfirm: (LocalDate, LocalDate) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var from by remember { mutableStateOf(initialFrom) }
    var to by remember { mutableStateOf(initialFrom.plusDays(6)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Aflys i en periode") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Alle gange i perioden aflyses. Resten af serien står stadig i kalenderen.", fontSize = 14.sp, color = Muted)
                OutlinedButton(onClick = { pickDate(context, from) { from = it } }, modifier = Modifier.fillMaxWidth()) {
                    Text("Fra ${Dates.long(from)}")
                }
                OutlinedButton(onClick = { pickDate(context, to) { to = it } }, modifier = Modifier.fillMaxWidth()) {
                    Text("Til og med ${Dates.long(to)}")
                }
                if (to.isBefore(from)) {
                    Text("Slutdatoen ligger før startdatoen.", color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(from, to) }, enabled = !to.isBefore(from)) { Text("Aflys") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Annullér") }
        },
    )
}

/** Ugens ugeplaner fra Aula, én linje pr. plan. Et tryk åbner planen. */
@Composable
private fun WeekplanBox(week: Int, plans: List<dk.familieapp.data.Weekplan>, onOpen: (dk.familieapp.data.Weekplan) -> Unit) {
    Surface(Modifier.fillMaxWidth().padding(top = 12.dp), shape = RoundedCornerShape(20.dp), color = Mint) {
        Column(Modifier.padding(vertical = 8.dp)) {
            plans.forEach { plan ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onOpen(plan) }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Outlined.MenuBook, contentDescription = null, Modifier.size(18.dp), tint = Green)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "Ugeplan uge $week" + if (plan.child.isNotBlank()) " · ${plan.child}" else "",
                        Modifier.weight(1f),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = Muted)
                }
            }
        }
    }
}

/** Et barns skema på én linje. Et tryk folder dagens timer ud. */
@Composable
private fun ScheduleRow(
    name: String,
    color: Color,
    summary: String,
    items: List<CalendarEvent>,
    day: LocalDate,
    zone: ZoneId,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpen: (CalendarEvent) -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Color.White),
    ) {
        AgendaRow(
            color = color,
            title = name,
            detail = summary,
            onClick = onToggle,
            icon = Icons.Outlined.School,
            trailing = if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
        )
        if (expanded) {
            items.forEach { event ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onOpen(event) }
                        .padding(start = 32.dp, end = 16.dp, top = 6.dp, bottom = 6.dp),
                ) {
                    Text(CalendarMath.timeLabel(event, day, zone), Modifier.width(96.dp), fontSize = 13.sp, color = Muted)
                    Text(event.title, Modifier.weight(1f), fontSize = 14.sp)
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun ToggleRow(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            if (detail.isNotBlank()) Text(detail, fontSize = 13.sp, color = Muted)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** Hvad kalenderen viser på denne telefon. Alt er slået til, indtil man selv slår noget fra. */
private class CalendarViewPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("kalendervisning", Context.MODE_PRIVATE).also {
        // Fra 0.40: alt slås til én gang, så ældre fravalg ikke hænger ved.
        if (!it.getBoolean("alt_til_v40", false)) it.edit().clear().putBoolean("alt_til_v40", true).apply()
    }
    fun get(key: String): Boolean = prefs.getBoolean(key, true)
    fun set(key: String, value: Boolean) = prefs.edit().putBoolean(key, value).apply()
}

/** Ugeplanens tekst med faget fedt i hvert punkt ("• Dansk: …") og dagene som overskrifter. */
private fun weekplanText(text: String) = androidx.compose.ui.text.buildAnnotatedString {
    text.lines().forEachIndexed { i, line ->
        if (i > 0) append("\n")
        val bullet = line.startsWith("• ")
        val colon = line.indexOf(": ")
        when {
            bullet && colon in 3..40 -> {
                append("• ")
                withStyle(androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.Bold)) { append(line.substring(2, colon)) }
                append(line.substring(colon))
            }
            !bullet && line.isNotBlank() && line.length < 40 && text.contains("\n• ") ->
                withStyle(androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.SemiBold, color = Muted)) { append(line) }
            else -> append(line)
        }
    }
}
