package dk.familieapp.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dk.familieapp.data.Aula
import dk.familieapp.data.AulaException
import dk.familieapp.data.AulaReminder
import dk.familieapp.data.AulaSnapshot
import dk.familieapp.data.AulaStorage
import dk.familieapp.data.AulaTokens
import dk.familieapp.data.ClaudeReminders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Aula-delen af appen. Alt gemmes kun på denne telefon og bruges kun af forældreprofiler.
 */
class AulaController(context: Context, private val scope: CoroutineScope) {
    private val storage = AulaStorage(context.applicationContext)

    var snapshot by mutableStateOf(storage.snapshot().migrated())
        private set
    var loggedIn by mutableStateOf(storage.tokens() != null)
        private set
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var claudeKey by mutableStateOf(storage.claudeKey())
        private set
    var claudeLoading by mutableStateOf(false)
        private set
    var claudeError by mutableStateOf<String?>(null)
        private set

    /** Kaldes med alt det hentede, når der er hentet fra Aula (bruges til ugeplanerne). */
    var onFetched: ((List<dk.familieapp.data.AulaItem>) -> Unit)? = null

    /** Login, der er i gang i WebView'et. */
    var pendingLogin: Aula.LoginRequest? = null

    private fun update(change: (AulaSnapshot) -> AulaSnapshot) {
        snapshot = change(snapshot)
        storage.saveSnapshot(snapshot)
    }

    private fun saveTokens(tokens: AulaTokens?) {
        storage.saveTokens(tokens)
        loggedIn = tokens != null
    }

    /** Kaldes, når login-siden sender appen videre med en kode. */
    fun finishLogin(redirectUrl: String, onDone: (Boolean) -> Unit) {
        val login = pendingLogin ?: return onDone(false)
        pendingLogin = null
        scope.launch {
            val result = runCatching { Aula.exchange(redirectUrl, login) }
            result.onSuccess {
                saveTokens(it)
                error = null
            }.onFailure { error = it.message }
            onDone(result.isSuccess)
            if (result.isSuccess) fetch()
        }
    }

    fun logout() {
        saveTokens(null)
        update { it.copy(items = emptyList(), reminders = emptyList(), fetchedAt = 0, remindersAt = 0) }
    }

    /** Henter beskeder, opslag og ugeplaner fra Aula. */
    fun fetch() {
        val tokens = storage.tokens() ?: return
        if (loading) return
        loading = true
        error = null
        scope.launch {
            val session = Aula.Session(tokens, snapshot.apiVersion) { storage.saveTokens(it) }
            runCatching { Aula.fetchAll(session) }
                .onSuccess { items ->
                    update {
                        it.copy(
                            items = items,
                            fetchedAt = System.currentTimeMillis(),
                            apiVersion = session.apiVersion,
                            parserVersion = Aula.PARSER_VERSION,
                        )
                    }
                    onFetched?.invoke(items)
                }
                .onFailure { e ->
                    if (e is AulaException && e.needsLogin) saveTokens(null)
                    error = (e as? AulaException)?.message ?: "Aula kunne ikke nås. Tjek internetforbindelsen."
                }
            loading = false
        }
    }

    fun saveClaudeKey(key: String) {
        storage.saveClaudeKey(key)
        claudeKey = key.trim()
    }

    /** Sender de hentede tekster til Claude og gemmer huskelisten. */
    fun askClaude() {
        if (claudeLoading || claudeKey.isBlank()) return
        claudeLoading = true
        claudeError = null
        val items = snapshot.items
        scope.launch {
            runCatching { ClaudeReminders.find(claudeKey, items) }
                .onSuccess { reminders -> update { it.copy(reminders = reminders, remindersAt = System.currentTimeMillis()) } }
                .onFailure { claudeError = it.message ?: "Claude kunne ikke nås." }
            claudeLoading = false
        }
    }

    fun markHandled(reminder: AulaReminder) = update { it.copy(handled = (it.handled + reminder.id).takeLast(500)) }
    fun unmarkHandled(reminder: AulaReminder) = update { it.copy(handled = it.handled - reminder.id) }

    /** Tilføjer en skemakalender (højst to). Er den der allerede, slås den bare til. */
    fun addCalendar(key: String, name: String) = update { s ->
        val others = s.calendars.filter { it.key != key }
        s.copy(calendars = (others + dk.familieapp.data.AulaCalendarChoice(key, name, true)).takeLast(dk.familieapp.data.AulaToCalendar.MAX_SCHEDULES))
    }

    fun removeCalendar(key: String) = update { s -> s.copy(calendars = s.calendars.filter { it.key != key }) }

    /** Om et skema vises på denne telefon. Slået til, indtil man slår det fra. */
    fun setCalendarOn(key: String, on: Boolean) = update { s ->
        if (s.calendars.any { it.key == key }) {
            s.copy(calendars = s.calendars.map { if (it.key == key) it.copy(on = on) else it })
        } else {
            s.copy(calendars = s.calendars + dk.familieapp.data.AulaCalendarChoice(key, "", on))
        }
    }

    fun isOn(key: String): Boolean = snapshot.calendars.firstOrNull { it.key == key }?.on ?: true

    /** Henter fra Aula, hvis det er mere end [hours] timer siden. */
    fun fetchIfOld(hours: Long = 6) {
        val old = System.currentTimeMillis() - snapshot.fetchedAt > hours * 3_600_000
        if (loggedIn && (old || snapshot.parserVersion < Aula.PARSER_VERSION)) fetch()
    }
}
