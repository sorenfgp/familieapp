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

    var snapshot by mutableStateOf(storage.snapshot())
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
                    update { it.copy(items = items, fetchedAt = System.currentTimeMillis(), apiVersion = session.apiVersion) }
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

    fun setCalendar(key: String, name: String) = update { it.copy(calendarKey = key, calendarName = name, calendarOn = true) }
    fun setCalendarOn(on: Boolean) = update { it.copy(calendarOn = on) }
}
