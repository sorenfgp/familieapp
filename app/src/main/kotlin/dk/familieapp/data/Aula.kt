package dk.familieapp.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.temporal.IsoFields
import java.util.concurrent.TimeUnit

/*
 * Aula har intet åbent API. Appen gør det samme som Aulas egen Android-app:
 * forælderen logger ind med MitID på Aulas login-side (i et WebView), og appen
 * får en adgangsnøgle og en fornyelsesnøgle (OAuth med PKCE). Endpoints og
 * klient-id er de samme som i open source-projekterne aula (nickknissen) og
 * hass-aula. Det kan holde op med at virke, når Aula ændrer noget.
 *
 * Alt fra Aula gemmes kun på telefonen (i en mappe, der ikke tages backup af),
 * aldrig i familiens fælles data, så børnenes enheder ikke kan se det.
 */

@Serializable
data class AulaTokens(
    val accessToken: String,
    val refreshToken: String = "",
    /** Millisekunder siden 1970. */
    val expiresAt: Long = 0,
)

/** En besked, et opslag eller en ugeplan fra Aula, som tekst. */
@Serializable
data class AulaItem(
    val id: String,
    /** "besked", "opslag" eller "ugeplan". */
    val kind: String,
    val title: String,
    val from: String = "",
    /** ISO-tidspunkt, fx 2026-11-28T14:05. Tomt, hvis Aula ikke oplyser det. */
    val time: String = "",
    val text: String = "",
    val children: List<String> = emptyList(),
    val unread: Boolean = false,
    val url: String = "",
)

/** En ting at huske, som Claude har fundet i Aula. */
@Serializable
data class AulaReminder(
    val id: String,
    /** yyyy-MM-dd, eller tom hvis der ikke står en dato. */
    val date: String = "",
    /** HH:mm eller tom. */
    val time: String = "",
    val title: String,
    val details: String = "",
    val child: String = "",
    /** "medbring", "frist", "arrangement" eller "andet". */
    val kind: String = "andet",
    val sourceId: String = "",
)

@Serializable
data class AulaSnapshot(
    val items: List<AulaItem> = emptyList(),
    val fetchedAt: Long = 0,
    val reminders: List<AulaReminder> = emptyList(),
    val remindersAt: Long = 0,
    /** Påmindelser, der er lagt i kalenderen eller skjult. */
    val handled: List<String> = emptyList(),
    val apiVersion: Int = Aula.FIRST_API_VERSION,
    /** Ældre udgave med én Aula-kalender. Flyttes til [calendars] ved indlæsning. */
    val calendarKey: String = "",
    val calendarName: String = "",
    val calendarOn: Boolean = true,
    /** Børnenes skemaer: op til to Google-kalendere abonneret fra Aula, på denne telefon. */
    val calendars: List<AulaCalendarChoice> = emptyList(),
    /** Hvornår alle kalendere sidst blev slået til som standard (0 = aldrig). */
    val defaultsVersion: Int = 0,
    /** Hvilken udgave af appens læsning af Aula, det hentede er lavet med. */
    val parserVersion: Int = 0,
) {
    /** Med den gamle enkelte kalender flyttet over i [calendars]. */
    fun migrated(): AulaSnapshot {
        val moved = if (calendars.isEmpty() && calendarKey.isNotBlank()) {
            copy(calendars = listOf(AulaCalendarChoice(calendarKey, calendarName, calendarOn)), calendarKey = "", calendarName = "")
        } else {
            this
        }
        // Fra 0.40 er alle skemaer slået til, indtil man selv slår et fra.
        return if (moved.defaultsVersion < 1) {
            moved.copy(calendars = moved.calendars.map { it.copy(on = true) }, defaultsVersion = 1)
        } else {
            moved
        }
    }
}

@Serializable
data class AulaCalendarChoice(val key: String, val name: String, val on: Boolean = true)

class AulaException(message: String, val needsLogin: Boolean = false) : Exception(message)

/** Filer i appens mappe uden backup. */
class AulaStorage(context: Context) {
    private val dir = File(context.noBackupFilesDir, "aula").apply { mkdirs() }
    private val tokensFile = File(dir, "tokens.json")
    private val snapshotFile = File(dir, "snapshot.json")
    private val keyFile = File(dir, "claude.key")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun tokens(): AulaTokens? = runCatching { json.decodeFromString(AulaTokens.serializer(), tokensFile.readText()) }.getOrNull()
    fun saveTokens(tokens: AulaTokens?) {
        if (tokens == null) tokensFile.delete() else tokensFile.writeText(json.encodeToString(AulaTokens.serializer(), tokens))
    }

    fun snapshot(): AulaSnapshot = runCatching { json.decodeFromString(AulaSnapshot.serializer(), snapshotFile.readText()) }.getOrElse { AulaSnapshot() }
    fun saveSnapshot(snapshot: AulaSnapshot) = snapshotFile.writeText(json.encodeToString(AulaSnapshot.serializer(), snapshot))

    fun claudeKey(): String = runCatching { keyFile.readText().trim() }.getOrDefault("")
    fun saveClaudeKey(key: String) {
        if (key.isBlank()) keyFile.delete() else keyFile.writeText(key.trim())
    }
}

object Aula {
    const val AUTH_BASE = "https://login.aula.dk"
    const val REDIRECT_URI = "https://app-private.aula.dk"
    private const val CLIENT_ID = "_99949a54b8b65423862aac1bf629599ed64231607a"
    private const val SCOPE = "aula-sensitive"
    private const val API = "https://www.aula.dk/api/v"
    const val FIRST_API_VERSION = 25

    /** Hæves, når appen læser Aula anderledes, så alt hentes igen. 2: fag i Meebook-ugeplaner. */
    const val PARSER_VERSION = 2
    const val PORTAL = "https://www.aula.dk/portal/#"
    private const val MIN_UDDANNELSE = "https://api.minuddannelse.net/aula"
    private const val MEEBOOK = "https://app.meebook.com/aulaapi"
    /** WebView'ets egen browser-id uden "wv", så MitID ser almindelig Chrome på mobil. */
    fun mobileUserAgent(webViewAgent: String): String =
        webViewAgent.replace("; wv)", ")").replace(Regex("""Version/\d+(\.\d+)* """), "")

    /** Reserve: login-siden udgiver sig for at være Chrome på en computer. */
    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Safari/537.36"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Safari/537.36"

    private val zone = ZoneId.of("Europe/Copenhagen")
    internal val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // ---------- Login (OAuth med PKCE) ----------

    data class LoginRequest(val url: String, val verifier: String, val state: String)

    private fun randomToken(bytes: Int): String {
        val data = ByteArray(bytes).also { SecureRandom().nextBytes(it) }
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(data)
    }

    fun challenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8))
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    fun newLogin(): LoginRequest {
        val verifier = randomToken(32)
        val state = randomToken(16)
        val url = "$AUTH_BASE/simplesaml/module.php/oidc/authorize.php".toHttpUrl().newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", CLIENT_ID)
            .addQueryParameter("scope", SCOPE)
            .addQueryParameter("redirect_uri", REDIRECT_URI)
            .addQueryParameter("state", state)
            .addQueryParameter("code_challenge", challenge(verifier))
            .addQueryParameter("code_challenge_method", "S256")
            .build().toString()
        return LoginRequest(url, verifier, state)
    }

    /** Er [url] Aulas svar efter login? Så indeholder den koden. */
    fun isRedirect(url: String): Boolean = url.startsWith(REDIRECT_URI)

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private suspend fun tokenRequest(form: FormBody): AulaTokens = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$AUTH_BASE/simplesaml/module.php/oidc/token.php")
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .post(form)
            .build()
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (response.code >= 500) throw AulaException("Aulas login svarer ikke lige nu (fejl ${response.code}).")
            if (!response.isSuccessful) throw AulaException("Login blev afvist af Aula. Log ind igen.", needsLogin = true)
            parseTokens(body, System.currentTimeMillis())
        }
    }

    fun parseTokens(body: String, now: Long, previousRefresh: String = ""): AulaTokens {
        val obj = json.parseToJsonElement(body).jsonObject
        val access = obj.str("access_token") ?: throw AulaException("Aula sendte ingen adgangsnøgle.", needsLogin = true)
        val expiresIn = (obj["expires_in"] as? JsonPrimitive)?.longOrNull ?: 3600
        return AulaTokens(access, obj.str("refresh_token") ?: previousRefresh, now + expiresIn * 1000)
    }

    /** Bytter koden fra login-siden til nøgler. */
    suspend fun exchange(redirectUrl: String, login: LoginRequest): AulaTokens {
        val url = redirectUrl.toHttpUrl()
        val code = url.queryParameter("code") ?: throw AulaException("Login blev ikke gennemført.", needsLogin = true)
        if (url.queryParameter("state") != login.state) throw AulaException("Login passede ikke sammen. Prøv igen.", needsLogin = true)
        return tokenRequest(
            FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("code", code)
                .add("client_id", CLIENT_ID)
                .add("redirect_uri", REDIRECT_URI)
                .add("code_verifier", login.verifier)
                .build(),
        )
    }

    suspend fun refresh(tokens: AulaTokens): AulaTokens {
        if (tokens.refreshToken.isBlank()) throw AulaException("Log ind med MitID igen.", needsLogin = true)
        val fresh = tokenRequest(
            FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", tokens.refreshToken)
                .add("client_id", CLIENT_ID)
                .build(),
        )
        return fresh.copy(refreshToken = fresh.refreshToken.ifBlank { tokens.refreshToken })
    }

    // ---------- Kald til Aula ----------

    /** En forbindelse med egne cookies. Fornyer nøglen, når den udløber, og finder API-versionen. */
    class Session(
        private var tokens: AulaTokens,
        var apiVersion: Int,
        private val onTokens: (AulaTokens) -> Unit,
    ) {
        private val cookies = mutableMapOf<String, Cookie>()
        private val client = http.newBuilder().cookieJar(object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                synchronized(this@Session.cookies) { cookies.forEach { this@Session.cookies[it.name] = it } }
            }

            override fun loadForRequest(url: HttpUrl): List<Cookie> =
                synchronized(cookies) { cookies.values.filter { it.matches(url) } }
        }).build()

        private suspend fun ensureFresh() {
            if (tokens.expiresAt - System.currentTimeMillis() < 60_000) {
                tokens = refresh(tokens)
                onTokens(tokens)
            }
        }

        /** Kalder metoden [method] og giver hele svaret (med "data"). */
        suspend fun call(method: String, params: List<Pair<String, String>> = emptyList()): JsonObject {
            ensureFresh()
            var renewed = false
            repeat(6) {
                val url = "$API$apiVersion/".toHttpUrl().newBuilder().apply {
                    addQueryParameter("method", method)
                    params.forEach { (k, v) -> addQueryParameter(k, v) }
                    addQueryParameter("access_token", tokens.accessToken)
                }.build()
                val (code, body) = get(url.toString())
                if (code == 410) {
                    apiVersion += 1 // Aula har skiftet API-version.
                    return@repeat
                }
                val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                val sub = (obj?.get("status") as? JsonObject)?.let { (it["subCode"] as? JsonPrimitive)?.longOrNull }
                val authFailed = code == 401 || sub == 9L || sub == 23L
                if (authFailed && !renewed) {
                    renewed = true
                    tokens = refresh(tokens)
                    onTokens(tokens)
                    return@repeat
                }
                if (authFailed) throw AulaException("Log ind med MitID igen.", needsLogin = true)
                if (sub == 8L) throw AulaException("Aula kræver MitID-login for at vise det.", needsLogin = true)
                if (code !in 200..299 || obj == null) throw AulaException("Aula svarede med fejl $code.")
                return obj
            }
            throw AulaException("Appen kunne ikke finde Aulas API. Aula har måske ændret noget.")
        }

        suspend fun get(url: String, headers: Map<String, String> = emptyMap()): Pair<Int, String> = withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .build()
            client.newCall(request).execute().use { it.code to (it.body?.string().orEmpty()) }
        }

        suspend fun widgetToken(widgetId: String): String? = runCatching {
            (call("aulaToken.getAulaToken", listOf("widgetId" to widgetId))["data"] as? JsonPrimitive)?.contentOrNull
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    data class Family(
        val childNames: Map<String, String>,
        val institutionProfileIds: List<String>,
        val childUserIds: List<String>,
        val institutionCodes: List<String>,
        val sessionUuid: String,
        val widgetIds: Set<String>,
    )

    suspend fun family(session: Session): Family {
        val profile = (session.call("profiles.getProfilesByLogin").data()?.get("profiles") as? JsonArray)
            ?.firstOrNull() as? JsonObject ?: throw AulaException("Aula sendte ingen profil.")
        val children = profile.objects("children")
        val context = session.call("profiles.getProfileContext", listOf("portalrole" to "guardian")).data()
        val widgets = ((context?.get("pageConfiguration") as? JsonObject)?.objects("widgetConfigurations").orEmpty())
            .mapNotNull { (it["widget"] as? JsonObject)?.str("widgetId") }.toSet()
        return Family(
            childNames = children.mapNotNull { c ->
                val name = c.str("name") ?: return@mapNotNull null
                (c.str("profileId") ?: c.str("id") ?: name) to name.substringBefore(' ')
            }.toMap(),
            institutionProfileIds = (profile.objects("institutionProfiles") + children).mapNotNull { it.str("id") }.distinct(),
            childUserIds = children.mapNotNull { it.str("userId") },
            institutionCodes = children.mapNotNull { (it["institutionProfile"] as? JsonObject)?.str("institutionCode") }.distinct(),
            sessionUuid = context?.str("userId").orEmpty(),
            widgetIds = widgets,
        )
    }

    /**
     * Henter beskeder fra de seneste [days] dage, de nyeste opslag og ugeplaner for denne og
     * næste uge (Min Uddannelse og Meebook, hvis skolen bruger dem).
     */
    suspend fun fetchAll(session: Session, today: LocalDate = LocalDate.now(zone), days: Long = 30): List<AulaItem> {
        val family = family(session)
        val since = today.minusDays(days).atStartOfDay()
        val items = mutableListOf<AulaItem>()

        val threads = session.call(
            "messaging.getThreads",
            listOf("sortOn" to "date", "orderDirection" to "desc", "page" to "0"),
        ).data()?.objects("threads").orEmpty()
        for (thread in threads.take(25)) {
            val latest = parseTime((thread["latestMessage"] as? JsonObject)?.str("sendDateTime"))
            if (latest != null && latest.isBefore(since)) continue
            val id = thread.str("id") ?: continue
            val messages = runCatching {
                session.call("messaging.getMessagesForThread", listOf("threadId" to id, "page" to "0", "limit" to "10"))
            }.getOrNull()?.let { parseMessages(it) }
            items += threadItem(thread, messages, family.childNames)
        }

        if (family.institutionProfileIds.isNotEmpty()) {
            runCatching {
                session.call(
                    "posts.getAllPosts",
                    listOf("parent" to "profile", "index" to "0", "limit" to "20") +
                        family.institutionProfileIds.map { "institutionProfileIds[]" to it },
                )
            }.getOrNull()?.let { items += parsePosts(it).filter { p -> p.time.isBlank() || !LocalDateTime.parse(p.time).isBefore(since) } }
        }

        items += weekplans(session, family, today)
        return items.sortedByDescending { it.time }
    }

    private fun week(date: LocalDate) = "%d-W%02d".format(date.get(IsoFields.WEEK_BASED_YEAR), date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR))

    private suspend fun weekplans(session: Session, family: Family, today: LocalDate): List<AulaItem> {
        if (family.childUserIds.isEmpty() || family.sessionUuid.isBlank()) return emptyList()
        val weeks = listOf(today, today.plusWeeks(1))
        val out = mutableListOf<AulaItem>()
        val mu = listOf("0029", "0023").firstOrNull { it in family.widgetIds }
        if (mu != null) {
            for (date in weeks) {
                val token = session.widgetToken(mu) ?: break
                val url = "$MIN_UDDANNELSE/ugebrev".toHttpUrl().newBuilder()
                    .addQueryParameter("assuranceLevel", "3")
                    .addQueryParameter("childFilter", family.childUserIds.joinToString(","))
                    .addQueryParameter("currentWeekNumber", week(date))
                    .addQueryParameter("institutionFilter", family.institutionCodes.joinToString(","))
                    .addQueryParameter("isMobileApp", "false")
                    .addQueryParameter("placement", "narrow")
                    .addQueryParameter("sessionUUID", family.sessionUuid)
                    .addQueryParameter("userProfile", "guardian")
                    .build()
                val (code, body) = runCatching { session.get(url.toString(), mapOf("Authorization" to "Bearer $token")) }.getOrNull() ?: continue
                if (code in 200..299) out += parseMinUddannelse(body, date)
            }
        }
        if ("0004" in family.widgetIds) {
            for (date in weeks) {
                val token = session.widgetToken("0004") ?: break
                val url = "$MEEBOOK/relatedweekplan/all".toHttpUrl().newBuilder()
                    .addQueryParameter("currentWeekNumber", week(date))
                    .addQueryParameter("userProfile", "guardian")
                    .apply {
                        family.childUserIds.forEach { addQueryParameter("childFilter[]", it) }
                        family.institutionCodes.forEach { addQueryParameter("institutionFilter[]", it) }
                    }.build()
                val headers = mapOf("Authorization" to "Bearer $token", "sessionUUID" to family.sessionUuid, "X-Version" to "1.0")
                val (code, body) = runCatching { session.get(url.toString(), headers) }.getOrNull() ?: continue
                if (code in 200..299) out += parseMeebook(body, date)
            }
        }
        return out
    }

    // ---------- Fortolkning af svarene (rene funktioner, testes uden net) ----------

    private fun JsonObject.data(): JsonObject? = this["data"] as? JsonObject

    internal fun JsonObject.str(key: String): String? = when (val v = this[key]) {
        is JsonPrimitive -> v.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
        else -> null
    }

    internal fun JsonObject.objects(key: String): List<JsonObject> =
        (this[key] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

    private fun JsonElement?.html(): String = when (this) {
        is JsonPrimitive -> contentOrNull.orEmpty()
        is JsonObject -> str("html") ?: str("text").orEmpty()
        else -> ""
    }

    /** Aula skriver tider med tidszone, med Z eller helt uden. Giver dansk tid. */
    fun parseTime(value: String?): LocalDateTime? {
        if (value.isNullOrBlank()) return null
        return runCatching { OffsetDateTime.parse(value).atZoneSameInstant(zone).toLocalDateTime() }.getOrNull()
            ?: runCatching { LocalDateTime.parse(value) }.getOrNull()
            ?: runCatching { LocalDate.parse(value.take(10)).atStartOfDay() }.getOrNull()
    }

    private fun iso(time: LocalDateTime?): String = time?.withSecond(0)?.withNano(0)?.toString().orEmpty()

    /** HTML til almindelig tekst med linjeskift. */
    fun plainText(html: String): String {
        if (html.isBlank()) return ""
        val doc: Document = Jsoup.parse(html)
        doc.outputSettings().prettyPrint(false)
        doc.select("br").after("\\n")
        doc.select("p, div, li, h1, h2, h3, h4, tr").before("\\n")
        doc.select("li").prepend("• ")
        val text = Parser.unescapeEntities(doc.text().replace("\\n", "\n"), false)
        return text.lines().map { it.trim() }.joinToString("\n").replace(Regex("\n{3,}"), "\n\n").trim()
    }

    data class ParsedMessage(val from: String, val time: LocalDateTime?, val text: String)

    fun parseMessages(response: JsonObject): List<ParsedMessage> =
        response.data()?.objects("messages").orEmpty()
            .filter { it.str("messageType").let { t -> t == null || t == "Message" || t == "MessageEdited" } }
            .map { m ->
                ParsedMessage(
                    from = (m["sender"] as? JsonObject)?.str("fullName").orEmpty(),
                    time = parseTime(m.str("sendDateTime")),
                    text = plainText(m["text"].html()),
                )
            }
            .filter { it.text.isNotBlank() }

    fun threadItem(thread: JsonObject, messages: List<ParsedMessage>?, childNames: Map<String, String>): AulaItem {
        val id = thread.str("id").orEmpty()
        val latest = thread["latestMessage"] as? JsonObject
        val sorted = messages.orEmpty().sortedBy { it.time }
        val text = if (sorted.isNotEmpty()) {
            sorted.joinToString("\n\n") { m ->
                listOf(m.from, m.time?.let { Dates.short(it.toLocalDate()) + " kl. " + "%02d.%02d".format(it.hour, it.minute) })
                    .filter { !it.isNullOrBlank() }.joinToString(", ") + ":\n" + m.text
            }
        } else {
            plainText(latest?.get("text").html())
        }
        return AulaItem(
            id = "besked-$id",
            kind = "besked",
            title = thread.str("subject") ?: "(Uden emne)",
            from = sorted.lastOrNull()?.from.orEmpty(),
            time = iso(sorted.lastOrNull()?.time ?: parseTime(latest?.str("sendDateTime"))),
            text = if (thread["sensitive"].let { it is JsonPrimitive && it.booleanOrNull == true } && text.isBlank()) {
                "Følsom besked. Åbn den i Aula."
            } else {
                text
            },
            children = thread.objects("regardingChildren").mapNotNull { c ->
                c.str("displayName")?.substringBefore(' ') ?: childNames[c.str("profileId")]
            },
            unread = (thread["read"] as? JsonPrimitive)?.booleanOrNull == false,
            url = "$PORTAL/beskeder/$id",
        )
    }

    fun parsePosts(response: JsonObject): List<AulaItem> =
        response.data()?.objects("posts").orEmpty().mapNotNull { p ->
            val id = p.str("id") ?: return@mapNotNull null
            val owner = p["ownerProfile"] as? JsonObject
            AulaItem(
                id = "opslag-$id",
                kind = "opslag",
                title = p.str("title") ?: "Opslag",
                from = owner?.str("fullName") ?: listOfNotNull(owner?.str("firstName"), owner?.str("lastName")).joinToString(" "),
                time = iso(parseTime(p.str("timestamp")) ?: parseTime(p.str("publishAt"))),
                text = plainText(p["content"].html()),
                url = "$PORTAL/overblik",
            )
        }

    /** Ugebreve fra Min Uddannelse: personer → institutioner → ugebreve. */
    fun parseMinUddannelse(body: String, weekOf: LocalDate): List<AulaItem> {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val monday = weekOf.with(java.time.DayOfWeek.MONDAY)
        val week = weekOf.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)
        return root.objects("personer").flatMap { person ->
            val child = person.str("navn").orEmpty().substringBefore(' ')
            person.objects("institutioner").flatMap { inst ->
                inst.objects("ugebreve").mapNotNull { letter ->
                    val text = plainText(letter.str("indhold").orEmpty())
                    if (text.isBlank()) return@mapNotNull null
                    AulaItem(
                        id = "ugeplan-mu-$child-$week-${letter.str("tilknytningId").orEmpty()}",
                        kind = "ugeplan",
                        title = "Ugebrev uge $week · ${letter.str("tilknytningNavn").orEmpty()}".trimEnd(' ', '·'),
                        from = inst.str("navn").orEmpty(),
                        time = monday.atStartOfDay().toString(),
                        text = text,
                        children = listOf(child).filter { it.isNotBlank() },
                        url = "$PORTAL/overblik",
                    )
                }
            }
        }
    }

    /**
     * Én opgave fra Meebook som "Fag: tekst". Faget står i "pill" (fx DANSK), og en evt. titel
     * kommer efter faget, hvis den ikke bare gentager det.
     */
    fun meebookTask(t: JsonObject): String? {
        val subject = t.str("pill")?.let { subjectName(it) }
        val title = t.str("title")?.trim()?.takeIf { it.isNotBlank() && !it.equals(subject, ignoreCase = true) }
        val content = plainText(t.str("content").orEmpty()).takeIf { it.isNotBlank() }
        val head = listOfNotNull(subject, title).joinToString(" – ")
        return when {
            head.isNotBlank() && content != null -> "$head: $content"
            head.isNotBlank() -> head
            else -> content
        }
    }

    /** "DANSK" → "Dansk", "MADKUNDSKAB" → "Madkundskab". Blandede bogstaver bevares. */
    fun subjectName(pill: String): String {
        val trimmed = pill.trim()
        return if (trimmed == trimmed.uppercase()) trimmed.lowercase().replaceFirstChar { it.titlecase() } else trimmed
    }

    /** Ugeplaner fra Meebook: én pr. barn med opgaver pr. dag. */
    fun parseMeebook(body: String, weekOf: LocalDate): List<AulaItem> {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonArray ?: return emptyList()
        val week = weekOf.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)
        val monday = weekOf.with(java.time.DayOfWeek.MONDAY)
        return root.mapNotNull { it as? JsonObject }.mapNotNull { student ->
            val child = student.str("name").orEmpty().substringBefore(' ')
            val text = student.objects("weekPlan").mapNotNull { day ->
                val tasks = day.objects("tasks").mapNotNull { t -> meebookTask(t) }
                if (tasks.isEmpty()) null else (day.str("date").orEmpty() + "\n" + tasks.joinToString("\n") { "• $it" })
            }.joinToString("\n\n")
            if (text.isBlank()) return@mapNotNull null
            AulaItem(
                id = "ugeplan-meebook-$child-$week",
                kind = "ugeplan",
                title = "Ugeplan uge $week",
                from = "Meebook",
                time = monday.atStartOfDay().toString(),
                text = text,
                children = listOf(child).filter { it.isNotBlank() },
                url = "$PORTAL/overblik",
            )
        }
    }
}

/** Fra Aula-huskeliste til familieappens kalender, uden dobbelte. */
object AulaToCalendar {
    const val MAX_SCHEDULES = 2
    private const val REF = "Aula-ref:"

    /** Ugeplanerne blandt det hentede, som de gemmes i appens data. */
    fun weekplans(items: List<AulaItem>, now: Long): List<Weekplan> = items.filter { it.kind == "ugeplan" }.mapNotNull { item ->
        val week = runCatching { LocalDateTime.parse(item.time).toLocalDate() }.getOrNull()
            ?.with(java.time.DayOfWeek.MONDAY) ?: return@mapNotNull null
        Weekplan(
            id = item.id,
            week = week.toString(),
            child = item.children.joinToString(", "),
            title = item.title,
            from = item.from,
            text = item.text,
            fetchedAt = now,
        )
    }

    /** Ugeplaner for ugen med [day], sorteret efter barn. */
    fun weekplansFor(plans: List<Weekplan>, day: LocalDate): List<Weekplan> {
        val monday = day.with(java.time.DayOfWeek.MONDAY).toString()
        return plans.filter { it.week == monday }.sortedWith(compareBy({ it.child }, { it.title }))
    }

    /** Beskrivelsen i Google-kalenderen: detaljer, kilde, en reference og "Hvem:" med barnet. */
    fun description(reminder: AulaReminder, sourceTitle: String?): String {
        val text = listOfNotNull(
            reminder.details.takeIf { it.isNotBlank() },
            sourceTitle?.let { "Fra Aula: $it" } ?: "Fra Aula",
            "$REF ${reminder.id}|${reminder.sourceId}",
        ).joinToString("\n\n")
        return EventWho.apply(text, reminder.child.takeIf { it.isNotBlank() }?.let { listOf(it) })
    }

    /** En aftale fra huskeliste-kalenderen i samme form som en gemt ting, så dobbelte kan findes. */
    fun fromCalendarEvent(event: CalendarEvent): AppEvent {
        val ref = event.description.lines().firstOrNull { it.trim().startsWith(REF) }
            ?.substringAfter(REF)?.trim().orEmpty()
        return AppEvent(
            id = ref.substringBefore('|').takeIf { it.isNotBlank() }?.let { "aula-$it" } ?: "cal-${event.eventId}",
            date = event.firstDay.toString(),
            title = event.title,
            child = EventWho.parse(event.description)?.firstOrNull().orEmpty(),
            sourceId = ref.substringAfter('|', ""),
        )
    }

    /** Gammel ting fra appens egen kalender som påmindelse, så den kan flyttes til Google-kalenderen. */
    fun fromAppEvent(event: AppEvent): AulaReminder = AulaReminder(
        id = event.id.removePrefix("aula-"),
        date = event.date,
        time = event.time,
        title = event.title,
        details = event.details,
        child = event.child,
        sourceId = event.sourceId,
    )

    private fun normalize(text: String) = text.lowercase().replace(Regex("[^a-zæøå0-9]+"), " ").trim()

    /** Kun ting med en dato hører hjemme i kalenderen. */
    fun fits(reminder: AulaReminder): Boolean = runCatching { LocalDate.parse(reminder.date) }.isSuccess

    fun eventId(reminder: AulaReminder) = "aula-" + reminder.id

    /**
     * Ligger tingen der allerede? Samme id, eller samme dag med samme titel, eller samme dag,
     * samme Aula-tekst og samme barn (Claude kan formulere titlen lidt forskelligt fra gang til gang).
     */
    fun isDuplicate(reminder: AulaReminder, existing: List<AppEvent>): Boolean = existing.any { e ->
        e.id == eventId(reminder) || (
            e.date == reminder.date && (
                normalize(e.title) == normalize(reminder.title) ||
                    (reminder.sourceId.isNotBlank() && e.sourceId == reminder.sourceId && e.child == reminder.child)
                )
            )
    }

    fun toEvent(reminder: AulaReminder, sourceTitle: String?): AppEvent = AppEvent(
        id = eventId(reminder),
        date = reminder.date,
        time = runCatching { java.time.LocalTime.parse(reminder.time.padStart(5, '0')) }.getOrNull()?.toString().orEmpty(),
        title = reminder.title,
        details = reminder.details,
        child = reminder.child,
        source = listOfNotNull("Aula", sourceTitle).joinToString(": "),
        sourceId = reminder.sourceId,
    )

    /** De ting, der skal gemmes, når man trykker "Gem alle": har dato og ligger der ikke i forvejen. */
    fun toAdd(reminders: List<AulaReminder>, existing: List<AppEvent>): List<AulaReminder> {
        val added = mutableListOf<AppEvent>()
        return reminders.filter { r ->
            fits(r) && !isDuplicate(r, existing + added) && added.add(toEvent(r, null))
        }
    }
}
