package dk.familieapp

import dk.familieapp.data.Aula
import dk.familieapp.data.AulaItem
import dk.familieapp.data.ClaudeReminders
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

class AulaTest {
    private fun obj(text: String) = Aula.json.parseToJsonElement(text).jsonObject

    @Test
    fun pkceChallengeIsSha256Base64Url() {
        assertEquals("zbkzFD9nfc_awXdCqH8hQJlgJK6pCdlsq6GDA-qroLo", Aula.challenge("testverifier-1234567890abcdefghijklmnop"))
    }

    @Test
    fun newLoginPointsAtAulasAuthorizePage() {
        val login = Aula.newLogin()
        assertTrue(login.url.startsWith("https://login.aula.dk/simplesaml/module.php/oidc/authorize.php?"))
        assertTrue(login.url.contains("code_challenge_method=S256"))
        assertTrue(login.url.contains("state=" + login.state))
        assertTrue(Aula.isRedirect("https://app-private.aula.dk/?code=abc&state=x"))
    }

    @Test
    fun readsTokens() {
        val tokens = Aula.parseTokens("""{"access_token":"a","refresh_token":"r","expires_in":3600}""", now = 1000)
        assertEquals("a", tokens.accessToken)
        assertEquals("r", tokens.refreshToken)
        assertEquals(1000 + 3_600_000L, tokens.expiresAt)
        // Uden ny fornyelsesnøgle beholdes den gamle.
        assertEquals("old", Aula.parseTokens("""{"access_token":"b"}""", 0, previousRefresh = "old").refreshToken)
    }

    @Test
    fun turnsHtmlIntoLines() {
        assertEquals(
            "Kære forældre\n\nHusk guf på fredag.\nMvh. Lise\n• Saftevand\n• Kage",
            Aula.plainText("<p>Kære forældre</p><p></p><p>Husk guf p&aring; fredag.<br>Mvh. Lise</p><ul><li>Saftevand</li><li>Kage</li></ul>"),
        )
    }

    @Test
    fun readsThreadWithMessages() {
        val thread = obj(
            """{"id":123,"subject":"Juleklip","read":false,"sensitive":false,
               "latestMessage":{"id":"m2","sendDateTime":"2026-11-28T14:05:00+01:00","text":{"html":"<p>Kort</p>"}},
               "regardingChildren":[{"profileId":7,"displayName":"Ida Hansen"}]}""",
        )
        val messages = Aula.parseMessages(
            obj(
                """{"status":{"code":0},"data":{"messages":[
                   {"id":"m2","messageType":"Message","sendDateTime":"2026-11-28T14:05:00+01:00","sender":{"fullName":"Lise Lærer"},"text":{"html":"<p>Husk guf til juleklip fredag.</p>"}},
                   {"id":"x","messageType":"RecipientAdded","text":""},
                   {"id":"m1","messageType":"Message","sendDateTime":"2026-11-27T09:00:00Z","sender":{"fullName":"Ole Far"},"text":{"html":"Hvad skal vi have med?"}}
                 ]}}""",
            ),
        )
        assertEquals(2, messages.size)
        val item = Aula.threadItem(thread, messages, emptyMap())
        assertEquals("besked-123", item.id)
        assertEquals("Juleklip", item.title)
        assertEquals("Lise Lærer", item.from)
        assertEquals("2026-11-28T14:05", item.time)
        assertEquals(listOf("Ida"), item.children)
        assertTrue(item.unread)
        // Ældste først, og hver besked med afsender.
        assertTrue(item.text.indexOf("Hvad skal vi have med?") < item.text.indexOf("Husk guf"))
        assertTrue(item.text.contains("Ole Far, 27. nov. kl. 10.00:") || item.text.contains("Ole Far, "))
        assertEquals("https://www.aula.dk/portal/#/beskeder/123", item.url)
    }

    @Test
    fun readsPosts() {
        val posts = Aula.parsePosts(
            obj(
                """{"data":{"posts":[{"id":9,"title":"Julefest","timestamp":"2026-11-20T08:00:00Z",
                   "ownerProfile":{"fullName":"SFO Solsikken"},"content":{"html":"<p>Julefest 10. december kl. 16.</p>"}}]}}""",
            ),
        )
        assertEquals("opslag-9", posts.single().id)
        assertEquals("SFO Solsikken", posts.single().from)
        assertEquals("Julefest 10. december kl. 16.", posts.single().text)
        assertEquals("2026-11-20T09:00", posts.single().time)
    }

    @Test
    fun readsWeekLettersFromMinUddannelse() {
        val body = """{"personer":[{"navn":"Ida Hansen","institutioner":[{"navn":"Skolen","ugebreve":[
            {"tilknytningId":5,"tilknytningNavn":"2.A","uge":49,"indhold":"<p>Tirsdag er der skovtur. Husk gummistøvler.</p>"},
            {"tilknytningId":6,"tilknytningNavn":"Kor","uge":49,"indhold":""}]}]}]}"""
        val items = Aula.parseMinUddannelse(body, LocalDate.of(2026, 12, 2))
        assertEquals(1, items.size)
        assertEquals("ugeplan", items[0].kind)
        assertEquals(listOf("Ida"), items[0].children)
        assertEquals("2026-11-30T00:00", items[0].time)
        assertTrue(items[0].title.contains("uge 49"))
    }

    @Test
    fun readsMeebookWeekplan() {
        val body = """[{"name":"Emil Hansen","unilogin":"emil1","weekPlan":[
            {"date":"mandag 30. nov.","tasks":[
              {"type":"assignment","pill":"DANSK","title":"","content":"<p>Du har lavet s. 10-11 i Stav til i dag.</p>"},
              {"type":"comment","pill":"MADKUNDSKAB","title":"Madkundskab","content":"Den står på pebernødder og risengrød"},
              {"type":"comment","pill":"","title":"Dansk","content":"<p>Læs side 4</p>"}]},
            {"date":"tirsdag 1. dec.","tasks":[]}]}]"""
        val item = Aula.parseMeebook(body, LocalDate.of(2026, 11, 30)).single()
        assertEquals(listOf("Emil"), item.children)
        assertEquals(
            "mandag 30. nov.\n• Dansk: Du har lavet s. 10-11 i Stav til i dag.\n" +
                "• Madkundskab: Den står på pebernødder og risengrød\n• Dansk: Læs side 4",
            item.text,
        )
        assertEquals("Idræt", Aula.subjectName("IDRÆT"))
        assertEquals("Natur/teknologi", Aula.subjectName("Natur/teknologi"))
    }

    @Test
    fun parsesTimesInDanishTime() {
        assertEquals(LocalDateTime.of(2026, 7, 1, 14, 0), Aula.parseTime("2026-07-01T12:00:00Z"))
        assertEquals(LocalDateTime.of(2026, 7, 1, 12, 0), Aula.parseTime("2026-07-01T12:00:00"))
    }

    @Test
    fun buildsClaudeRequestWithSchema() {
        val items = listOf(AulaItem(id = "besked-1", kind = "besked", title = "Juleklip", text = "Husk guf fredag", time = "2026-11-28T14:05"))
        val body = ClaudeReminders.requestBody(items, LocalDate.of(2026, 11, 30))
        val root = obj(body)
        assertEquals(ClaudeReminders.MODEL, root["model"].toString().trim('"'))
        assertTrue("output_config" in root)
        assertTrue(body.contains("besked-1"))
        assertTrue(body.contains("den 2026-11-30"))
    }

    @Test
    fun readsClaudeAnswerAndDropsPastDates() {
        val answer = """{"reminders":[
            {"date":"2026-12-04","time":"","title":"Medbring guf til juleklip","details":"Ida skal have guf med.","child":"Ida","kind":"medbring","source":"besked-1"},
            {"date":"2026-11-20","time":"","title":"Gammel ting","details":"","child":"","kind":"andet","source":"x"},
            {"date":"","time":"","title":"Aflever samtykke","details":"","child":"","kind":"frist","source":"opslag-2"},
            {"date":"2026-12-02","time":"8:15","title":"Skovtur","details":"","child":"","kind":"bogstavsuppe","source":"u"}
        ]}"""
        val body = """{"id":"msg","type":"message","role":"assistant","content":[
            {"type":"thinking","thinking":"..."},
            {"type":"text","text":${Aula.json.encodeToString(kotlinx.serialization.json.JsonPrimitive.serializer(), kotlinx.serialization.json.JsonPrimitive(answer))}}]}"""
        val reminders = ClaudeReminders.parseResponse(body, LocalDate.of(2026, 11, 30))
        assertEquals(listOf("Skovtur", "Medbring guf til juleklip", "Aflever samtykke"), reminders.map { it.title })
        assertEquals("andet", reminders[0].kind)
        assertEquals("8:15", reminders[0].time)
        assertEquals("Ida", reminders[1].child)
    }

    @Test
    fun explainsSpendLimitsInDanish() {
        val own = ClaudeReminders.errorMessage(
            400,
            """{"type":"error","error":{"type":"invalid_request_error","message":"You have reached your specified API usage limits. You will regain access on 2026-12-01 at 00:00 UTC."}}""",
        )
        assertTrue(own.startsWith("Jeres eget beløbsloft"))
        assertTrue(own.contains("1. december"))
        assertTrue(own.contains("Spend limits"))

        val tier = ClaudeReminders.errorMessage(
            429,
            """{"type":"error","error":{"type":"rate_limit_error","message":"You have reached your API usage limits: your organization has crossed its monthly API usage threshold. You will regain access on 2027-01-01 at 00:00 UTC.","details":{"error_code":"enforced_spend_limit_reached"}}}""",
        )
        assertTrue(tier.startsWith("Kontoens månedlige loft"))
        assertTrue(tier.contains("1. januar"))

        val credit = ClaudeReminders.errorMessage(
            400,
            """{"type":"error","error":{"type":"invalid_request_error","message":"Your credit balance is too low to access the Anthropic API. Please go to Plans & Billing to upgrade or purchase credits."}}""",
        )
        assertTrue(credit.startsWith("Der er ikke flere kreditter"))

        assertTrue(ClaudeReminders.errorMessage(429, """{"type":"error","error":{"type":"rate_limit_error","message":"Rate limited"}}""").contains("for mange kald"))
        assertTrue(ClaudeReminders.errorMessage(401, "").contains("API-nøglen"))
        assertEquals("Claude svarede med fejl 500.", ClaudeReminders.errorMessage(500, "ikke json"))
    }

    @Test
    fun hidesWebViewFromMitid() {
        val wv = "Mozilla/5.0 (Linux; Android 14; Pixel 8; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/131.0.6778.135 Mobile Safari/537.36"
        assertEquals(
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.135 Mobile Safari/537.36",
            Aula.mobileUserAgent(wv),
        )
    }

    @Test
    fun appEventsBecomeCalendarEvents() {
        val zone = java.time.ZoneId.of("Europe/Copenhagen")
        val allDay = dk.familieapp.data.AppCalendar.asEvent(dk.familieapp.data.AppEvent(id = "a", date = "2026-12-04", title = "Guf"), zone)!!
        assertTrue(allDay.allDay)
        assertTrue(allDay.isOn(LocalDate.of(2026, 12, 4)))
        assertTrue(!allDay.isOn(LocalDate.of(2026, 12, 5)))
        val timed = dk.familieapp.data.AppCalendar.asEvent(dk.familieapp.data.AppEvent(id = "b", date = "2026-12-04", time = "08:15", title = "Skovtur"), zone)!!
        assertTrue(!timed.allDay)
        assertEquals(LocalDateTime.of(2026, 12, 4, 8, 15).atZone(zone).toInstant().toEpochMilli(), timed.begin)
        assertEquals(null, dk.familieapp.data.AppCalendar.asEvent(dk.familieapp.data.AppEvent(id = "c", date = ""), zone))
    }

    @Test
    fun savesAllWithoutDuplicates() {
        fun r(id: String, date: String, title: String, source: String = "besked-1", child: String = "") =
            dk.familieapp.data.AulaReminder(id = id, date = date, title = title, sourceId = source, child = child)
        val reminders = listOf(
            r("1", "2026-12-04", "Medbring guf til juleklip", child = "Ida"),
            r("2", "", "Aflever samtykke"),
            r("3", "2026-12-02", "Skovtur", source = "ugeplan-1"),
            r("4", "2026-12-02", "Skovtur!", source = "opslag-2"),
        )
        val first = AulaToCalendarTest.add(reminders, emptyList())
        // Uden dato kommer ikke med, og "Skovtur!" er den samme som "Skovtur".
        assertEquals(listOf("1", "3"), first.map { it.id })

        val saved = first.map { dk.familieapp.data.AulaToCalendar.toEvent(it, null) }
        assertTrue(AulaToCalendarTest.add(reminders, saved).isEmpty())

        // Claude har formuleret titlen anderledes, men samme dag, tekst og barn: stadig dobbelt.
        val reworded = r("9", "2026-12-04", "Husk guf til juleklippedag", child = "Ida")
        assertTrue(AulaToCalendarTest.add(listOf(reworded), saved).isEmpty())
        // En anden dag er en ny ting.
        assertEquals(1, AulaToCalendarTest.add(listOf(r("10", "2026-12-11", "Medbring guf til juleklip", child = "Ida")), saved).size)
        assertEquals("08:15", dk.familieapp.data.AulaToCalendar.toEvent(r("5", "2026-12-02", "x").copy(time = "8:15"), null).time)
    }

    private object AulaToCalendarTest {
        fun add(r: List<dk.familieapp.data.AulaReminder>, existing: List<dk.familieapp.data.AppEvent>) =
            dk.familieapp.data.AulaToCalendar.toAdd(r, existing)
    }

    @Test
    fun weekplansAreStoredPerWeek() {
        val items = listOf(
            AulaItem(id = "ugeplan-mu-Ida-49-5", kind = "ugeplan", title = "Ugebrev uge 49", time = "2026-11-30T00:00", text = "Skovtur", children = listOf("Ida")),
            AulaItem(id = "ugeplan-meebook-Emil-50", kind = "ugeplan", title = "Ugeplan uge 50", time = "2026-12-07T00:00", text = "Dansk", children = listOf("Emil")),
            AulaItem(id = "besked-1", kind = "besked", title = "x", time = "2026-11-30T10:00"),
        )
        val plans = dk.familieapp.data.AulaToCalendar.weekplans(items, now = 5)
        assertEquals(listOf("2026-11-30", "2026-12-07"), plans.map { it.week })
        // Samme uge uanset hvilken dag der er valgt.
        assertEquals(listOf("Ida"), dk.familieapp.data.AulaToCalendar.weekplansFor(plans, LocalDate.of(2026, 12, 6)).map { it.child })
        assertEquals(listOf("Emil"), dk.familieapp.data.AulaToCalendar.weekplansFor(plans, LocalDate.of(2026, 12, 7)).map { it.child })
    }

    @Test
    fun reminderDescriptionRoundTrips() {
        val reminder = dk.familieapp.data.AulaReminder(id = "abc", date = "2026-12-04", title = "Medbring guf", details = "Til juleklip.", child = "Ida", sourceId = "besked-1")
        val description = dk.familieapp.data.AulaToCalendar.description(reminder, "Juleklip")
        assertTrue(description.contains("Fra Aula: Juleklip"))
        assertTrue(description.endsWith("Hvem: Ida"))
        val event = dk.familieapp.data.CalendarEvent(
            eventId = 7, title = "Medbring guf", begin = 0, end = 0, allDay = true, location = "", calendarId = 1, color = 0,
            firstDay = LocalDate.of(2026, 12, 4), lastDay = LocalDate.of(2026, 12, 4), description = description,
        )
        val back = dk.familieapp.data.AulaToCalendar.fromCalendarEvent(event)
        assertEquals("aula-abc", back.id)
        assertEquals("besked-1", back.sourceId)
        assertEquals("Ida", back.child)
        // Den gemte aftale fanges som dobbelt, også hvis Claude har en ny formulering.
        assertTrue(dk.familieapp.data.AulaToCalendar.isDuplicate(reminder.copy(id = "new", title = "Guf til juleklip"), listOf(back)))
    }

    @Test
    fun oldSingleAulaCalendarIsMigrated() {
        val old = dk.familieapp.data.AulaSnapshot(calendarKey = "k1", calendarName = "Ida skema", calendarOn = false)
        val migrated = old.migrated()
        // Flyttet over og slået til som standard.
        assertEquals(listOf(dk.familieapp.data.AulaCalendarChoice("k1", "Ida skema", true)), migrated.calendars)
        // Et fravalg efter opdateringen bliver stående.
        val off = migrated.copy(calendars = listOf(dk.familieapp.data.AulaCalendarChoice("k1", "Ida skema", false)))
        assertEquals(false, off.migrated().calendars.single().on)
        assertEquals("", migrated.calendarKey)
        assertEquals(migrated, migrated.migrated())
    }

    @Test
    fun summarizesScheduleOnOneLine() {
        val zone = java.time.ZoneId.of("Europe/Copenhagen")
        val day = LocalDate.of(2026, 12, 2)
        fun lesson(h: Int, m: Int, len: Long) = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli().let { b ->
            dk.familieapp.data.CalendarEvent(
                eventId = b, title = "Time", begin = b, end = b + len * 60_000, allDay = false, location = "", calendarId = 1, color = 0,
                firstDay = day, lastDay = day,
            )
        }
        val lessons = listOf(lesson(10, 0, 45), lesson(8, 0, 45), lesson(13, 15, 45))
        assertEquals("08.00–14.00 · 3 timer", dk.familieapp.data.CalendarMath.daySummary(lessons, day, zone))
        assertEquals("", dk.familieapp.data.CalendarMath.daySummary(lessons, day.plusDays(1), zone))
        assertEquals(8 * 60, dk.familieapp.data.CalendarMath.minutesOn(lessons[1], day, zone))
    }

    @Test
    fun calendarsWithSameIdButDifferentNamesStaySeparate() {
        fun cal(id: Long, key: String, name: String, account: String = "a@gmail.com", write: Boolean = false, synced: Boolean = true) =
            dk.familieapp.data.DeviceCalendar(id, key, name, account, 0, write, synced = synced)
        val list = dk.familieapp.data.CalendarKeys.disambiguate(
            listOf(
                cal(1, "aula@import", "Ida skema"),
                cal(2, "aula@import", "Noah skema"),
                cal(3, "fam@group", "Familien", write = true),
                cal(4, "fam@group", "Familien", account = "b@gmail.com", write = false),
            ),
        )
        assertEquals(listOf("aula@import|Ida skema", "aula@import|Noah skema", "fam@group", "fam@group"), list.map { it.key })
        assertEquals(2L, dk.familieapp.data.CalendarKeys.find("aula@import|Noah skema", list)!!.id)
        // En gammel nøgle uden navn finder stadig en af dem.
        assertEquals(1L, dk.familieapp.data.CalendarKeys.find("aula@import", list)!!.id)
        // Samme kalender via to konti: den med skriveadgang vælges.
        assertEquals(3L, dk.familieapp.data.CalendarKeys.find("fam@group", list)!!.id)
    }
}
