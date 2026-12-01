package dk.familieapp.ui

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dk.familieapp.data.Addition
import dk.familieapp.data.Dates
import dk.familieapp.data.KIND_DINNER
import dk.familieapp.data.Offer
import dk.familieapp.data.Offers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import dk.familieapp.data.HomeCards
import dk.familieapp.data.AppEvent
import dk.familieapp.data.MitTog
import dk.familieapp.data.TrainStatus
import dk.familieapp.data.Weather
import dk.familieapp.data.WeatherService
import dk.familieapp.data.CalendarMirror
import dk.familieapp.data.CalendarSyncInfo
import dk.familieapp.data.CalendarRequest
import dk.familieapp.data.CategoryOverride
import dk.familieapp.data.MirroredEvent
import kotlinx.coroutines.launch
import dk.familieapp.data.CHORE_APPROVED
import dk.familieapp.data.CHORE_DONE
import dk.familieapp.data.CHORE_MISSED
import dk.familieapp.data.CHORE_OPEN
import dk.familieapp.data.Categories
import dk.familieapp.data.ChoreEntry
import dk.familieapp.data.ChoreTemplate
import dk.familieapp.data.Col
import dk.familieapp.data.Cols
import dk.familieapp.data.FamilySettings
import dk.familieapp.data.FamilyStore
import dk.familieapp.data.FirestoreStore
import dk.familieapp.data.Ingredient
import dk.familieapp.data.LocalStore
import dk.familieapp.data.Pins
import dk.familieapp.data.PlannedMeal
import dk.familieapp.data.Profile
import dk.familieapp.data.ROLE_PARENT
import dk.familieapp.data.Recipe
import dk.familieapp.data.RecipeImage
import kotlinx.coroutines.flow.Flow
import dk.familieapp.data.Session
import dk.familieapp.data.ShoppingItem
import dk.familieapp.data.ShoppingMerge
import dk.familieapp.data.Staple
import dk.familieapp.data.newId
import dk.familieapp.data.onDate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.io.File
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModel(app: Application) : AndroidViewModel(app) {
    val session = Session(app)
    private val prefs = app.getSharedPreferences("profile", Context.MODE_PRIVATE)
    private val localFile = File(app.filesDir, "familie-v2.json")

    private fun currentStore(): FamilyStore? = when {
        !session.firebaseEnabled -> LocalStore(localFile)
        else -> session.householdId?.let { FirestoreStore(it) }
    }

    private val _store = MutableStateFlow(currentStore())

    /** Null betyder: Firebase er sat op, men telefonen er ikke med i en familie endnu. */
    val store: StateFlow<FamilyStore?> = _store

    private fun <T : Any> observe(col: Col<T>): StateFlow<List<T>> =
        _store.flatMapLatest { s -> if (s == null) flowOf(emptyList()) else s.observe(col) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Som [observe], men null indtil data er hentet første gang. */
    private fun <T : Any> observeOrNull(col: Col<T>): StateFlow<List<T>?> =
        _store.flatMapLatest { s -> if (s == null) flowOf(null) else s.observe(col) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val recipes: StateFlow<List<Recipe>> = observe(Cols.recipes)
    val meals: StateFlow<List<PlannedMeal>> = observe(Cols.meals)
    val shopping: StateFlow<List<ShoppingItem>> = observe(Cols.shopping)
    val staples: StateFlow<List<Staple>> = observe(Cols.staples)
    val choreTemplates: StateFlow<List<ChoreTemplate>> = observe(Cols.choreTemplates)
    val chores: StateFlow<List<ChoreEntry>> = observe(Cols.chores)
    val profiles: StateFlow<List<Profile>?> = observeOrNull(Cols.profiles)
    val settings: StateFlow<FamilySettings?> = observeOrNull(Cols.settings)
        .map { list -> list?.let { it.firstOrNull { s -> s.id == "main" } ?: FamilySettings() } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // ---- Hvem bruger telefonen ----

    private fun householdKey(): String = session.householdId ?: "local"
    private fun profileKey(): String = "profile_" + householdKey()
    private val profileId = MutableStateFlow(prefs.getString(profileKey(), null))

    /** Profilen, der er valgt på denne enhed. */
    val me: StateFlow<Profile?> = combine(profiles, profileId) { list, id -> list?.firstOrNull { it.id == id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val isParent: Boolean get() = me.value?.role == ROLE_PARENT
    private val myId: String get() = me.value?.id.orEmpty()

    private fun now(): Long = System.currentTimeMillis()

    private fun <T : Any> put(col: Col<T>, item: T) {
        _store.value?.save(col, listOf(item))
    }

    // Skærmtilstand, der skal overleve skift mellem faner.
    var mealTab by mutableIntStateOf(0)
    var shoppingTab by mutableIntStateOf(0)
    var choreTab by mutableIntStateOf(0)

    /** Opskrift på vej ind i redigeringsskærmen (ny eller importeret). */
    var draft by mutableStateOf<Recipe?>(null)

    /** Aula-overblikket. Gemmes kun på denne telefon. */
    val aula by lazy {
        AulaController(getApplication<Application>(), viewModelScope).also { it.onFetched = { items -> saveWeekplans(items) } }
    }

    /** Retten på madplanen, som en ny opskrift skal kobles til, når den gemmes. */
    var linkMeal: PlannedMeal? = null

    /** Kobler [linkMeal] til den gemte opskrift. Rettens navn på madplanen bevares. */
    fun linkPendingMeal(recipeId: String) {
        val pending = linkMeal ?: return
        linkMeal = null
        val current = meals.value.firstOrNull { it.id == pending.id } ?: pending
        saveMeal(current.copy(recipeId = recipeId))
    }

    // ---- Familie ----

    private fun refreshHousehold() {
        _store.value = currentStore()
        profileId.value = prefs.getString(profileKey(), null)
    }

    suspend fun createHousehold(name: String) {
        session.createHousehold(name)
        refreshHousehold()
    }

    suspend fun joinHousehold(code: String) {
        session.joinHousehold(code)
        refreshHousehold()
    }

    fun leaveHousehold() {
        session.leaveHousehold()
        refreshHousehold()
    }

    // ---- Profiler og PIN ----

    fun selectProfile(id: String?) {
        prefs.edit().putString(profileKey(), id).apply()
        profileId.value = id
    }

    fun saveProfile(profile: Profile): Profile {
        val saved = if (profile.id.isBlank()) profile.copy(id = newId()) else profile
        put(Cols.profiles, saved)
        return saved
    }

    fun deleteProfile(id: String) {
        _store.value?.delete(Cols.profiles, listOf(id))
    }

    fun hasPin(): Boolean = settings.value?.parentPinHash?.isNotBlank() == true

    fun checkPin(pin: String): Boolean =
        !hasPin() || Pins.hash(householdKey(), pin) == settings.value?.parentPinHash

    private fun saveSettings(change: (FamilySettings) -> FamilySettings) {
        put(Cols.settings, change(settings.value ?: FamilySettings()))
    }

    fun setPin(pin: String) = saveSettings { it.copy(parentPinHash = Pins.hash(householdKey(), pin)) }

    fun setFamilyCalendar(key: String, name: String) = saveSettings { it.copy(calendarKey = key, calendarName = name) }

    /**
     * Børnenes skemakalendere. Valget gælder hele familien; om et skema vises, vælges på hver telefon.
     */
    fun aulaSchedules(s: FamilySettings?): List<dk.familieapp.data.AulaCalendarChoice> {
        val keys = s?.aulaScheduleKeys.orEmpty()
        val names = s?.aulaScheduleNames.orEmpty()
        return keys.mapIndexed { i, key -> dk.familieapp.data.AulaCalendarChoice(key, names.getOrElse(i) { key }, aula.isOn(key)) }
    }

    fun addAulaSchedule(key: String, name: String) = saveSettings { s ->
        val pairs = (s.aulaScheduleKeys.zip(s.aulaScheduleNames).filter { it.first != key } + (key to name))
            .takeLast(dk.familieapp.data.AulaToCalendar.MAX_SCHEDULES)
        s.copy(aulaScheduleKeys = pairs.map { it.first }, aulaScheduleNames = pairs.map { it.second })
    }.also { aula.setCalendarOn(key, true); syncCalendar(force = true) }

    fun removeAulaSchedule(key: String) = saveSettings { s ->
        val pairs = s.aulaScheduleKeys.zip(s.aulaScheduleNames).filter { it.first != key }
        s.copy(aulaScheduleKeys = pairs.map { it.first }, aulaScheduleNames = pairs.map { it.second })
    }

    /** Skemaer valgt på denne telefon før 0.41 bliver til familiens valg. */
    fun migrateAulaSchedules() {
        val s = settings.value ?: return
        if (!isParent || s.aulaScheduleKeys.isNotEmpty()) return
        val local = aula.snapshot.calendars.filter { it.name.isNotBlank() }
        if (local.isEmpty()) return
        saveSettings { it.copy(aulaScheduleKeys = local.map { c -> c.key }, aulaScheduleNames = local.map { c -> c.name }) }
    }

    private val scheduleMirrors = mutableMapOf<String, StateFlow<List<MirroredEvent>>>()

    /** Kopien af et skema fra en anden forælders telefon. */
    fun aulaScheduleMirror(key: String): StateFlow<List<MirroredEvent>> =
        scheduleMirrors.getOrPut(key) { observe(dk.familieapp.data.Cols.aulaSchedule(key)) }

    /** Google-kalenderen til Aula-huskelisten. Gælder hele familien. */
    fun setAulaReminderCalendar(key: String, name: String) = saveSettings { it.copy(aulaReminderKey = key, aulaReminderName = name) }

    /** Første profil i en ny familie: en forælder, som også vælger PIN. */
    fun createFirstParent(name: String, pin: String) {
        setPin(pin)
        val profile = saveProfile(Profile(name = name, role = ROLE_PARENT, color = 0))
        selectProfile(profile.id)
    }

    // ---- Opskrifter ----

    fun saveRecipe(recipe: Recipe): String {
        val saved = if (recipe.id.isBlank()) recipe.copy(id = newId(), createdAt = now()) else recipe
        put(Cols.recipes, saved)
        return saved.id
    }

    fun deleteRecipe(id: String) {
        _store.value?.delete(Cols.recipes, listOf(id))
        _store.value?.delete(Cols.recipeImages, listOf(id))
    }

    /** Billedet af en opskrift, eller null hvis den ikke har et. */
    fun recipeImage(id: String): Flow<RecipeImage?> =
        _store.flatMapLatest { s -> if (s == null || id.isBlank()) flowOf(null) else s.observeOne(Cols.recipeImages, id) }

    /** Gemmer eller fjerner (null) billedet af en opskrift. */
    fun saveRecipeImage(id: String, data: String?) {
        val store = _store.value ?: return
        if (data == null) store.delete(Cols.recipeImages, listOf(id)) else store.save(Cols.recipeImages, listOf(RecipeImage(id, data)))
    }

    // ---- Madplan ----

    /** Gemmer en ret. Uden id bliver det en ny ret på dagen, så en dag kan have flere retter. */
    fun saveMeal(meal: PlannedMeal) {
        if (!isParent || meal.title.isBlank()) return
        put(Cols.meals, if (meal.id.isBlank()) meal.copy(id = newId(), order = now()) else meal)
    }

    /** Lægger en opskrift på dagen som en ekstra ret. */
    fun planRecipe(date: LocalDate, recipe: Recipe) {
        val cook = meals.value.onDate(date.toString()).map { it.cook }.firstOrNull { it.isNotBlank() }.orEmpty()
        saveMeal(PlannedMeal(date = date.toString(), title = recipe.name, recipeId = recipe.id, cook = cook))
    }

    /** Retten, der er valgt til at bytte plads med en anden. */
    var swapMeal by mutableStateOf<PlannedMeal?>(null)

    /** Bytter dag og rækkefølge mellem to retter. */
    fun swapMeals(a: PlannedMeal, b: PlannedMeal) {
        swapMeal = null
        if (!isParent || a.id.ifBlank { a.date } == b.id.ifBlank { b.date }) return
        val store = _store.value ?: return
        // Ældre retter har datoen som id. De får et rigtigt id, så de kan flytte dag.
        val legacy = listOf(a, b).filter { it.id.isBlank() }.map { it.date }
        if (legacy.isNotEmpty()) store.delete(Cols.meals, legacy)
        store.save(
            Cols.meals,
            listOf(
                a.copy(id = a.id.ifBlank { newId() }, date = b.date, order = b.order),
                b.copy(id = b.id.ifBlank { newId() }, date = a.date, order = a.order),
            ),
        )
    }

    /** Flytter en ret til en anden dag, efter dagens andre retter. */
    fun moveMeal(meal: PlannedMeal, date: LocalDate) {
        swapMeal = null
        if (!isParent || meal.date == date.toString()) return
        val store = _store.value ?: return
        if (meal.id.isBlank()) store.delete(Cols.meals, listOf(meal.date))
        store.save(Cols.meals, listOf(meal.copy(id = meal.id.ifBlank { newId() }, date = date.toString(), order = now())))
    }

    fun removeMeal(meal: PlannedMeal) {
        if (!isParent) return
        _store.value?.delete(Cols.meals, listOf(meal.id.ifBlank { meal.date }))
    }

    // ---- Forslag til madplanen ud fra ugens tilbud ----

    /** Fundne tilbud pr. søgeord, fra alle fire kæder. Butiksvalget filtreres først ved visning. */
    var offerData by mutableStateOf<Result<Map<String, List<Offer>>>?>(null)
        private set
    var offersLoading by mutableStateOf(false)
        private set
    private val offerCache = mutableMapOf<String, List<Offer>>()
    private var offerCacheWeek = ""

    /**
     * Slår ingredienserne fra familiens aftensretter op i ugens tilbud og sorterer retterne efter,
     * hvor mange ingredienser der er på tilbud. Opslagene huskes resten af ugen.
     */
    fun loadOfferSuggestions(force: Boolean = false) {
        if (offersLoading) return
        val today = LocalDate.now()
        val week = "${today.year}-${Dates.weekNumber(today)}"
        if (force || week != offerCacheWeek) {
            offerCache.clear()
            offerCacheWeek = week
        }
        val dinners = recipes.value.filter { it.kind == KIND_DINNER }
        val keywords = dinners.flatMap { it.ingredients }.mapNotNull { Offers.keyword(it.name) }.distinct()
        val missing = keywords.filter { it !in offerCache }
        offersLoading = true
        viewModelScope.launch {
            offerData = runCatching {
                var failures = 0
                missing.chunked(4).forEach { chunk ->
                    coroutineScope {
                        chunk.map { keyword ->
                            async { keyword to runCatching { Offers.search(keyword) } }
                        }.awaitAll()
                    }.forEach { (keyword, result) ->
                        result.onSuccess { offerCache[keyword] = it }.onFailure { failures++ }
                    }
                }
                if (missing.isNotEmpty() && failures == missing.size) error("Tilbuddene kunne ikke hentes")
                offerCache.toMap()
            }
            offersLoading = false
        }
    }

    // ---- Kort på forsiden: vejr og S-tog ----

    var weather by mutableStateOf<Result<Weather>?>(null)
        private set
    private var weatherAt = 0L

    /** Henter vejret højst hvert 15. minut. */
    fun loadWeather() {
        if (now() - weatherAt < 15 * 60 * 1000L && weather?.isSuccess == true) return
        weatherAt = now()
        viewModelScope.launch { weather = runCatching { WeatherService.hillerod() } }
    }

    var matches by mutableStateOf<Result<List<dk.familieapp.data.Match>>?>(null)
        private set
    private var matchesAt = 0L

    /** Henter landsholdets kommende kampe højst hver 6. time. */
    fun loadMatches(force: Boolean = false) {
        if (!force && now() - matchesAt < 6 * 60 * 60 * 1000L && matches?.isSuccess == true) return
        matchesAt = now()
        viewModelScope.launch { matches = runCatching { dk.familieapp.data.Football.upcoming() } }
    }

    var train by mutableStateOf<Result<TrainStatus>?>(null)
        private set
    private var trainAt = 0L

    /** Henter S-togets afgange højst hvert minut, men straks når morgen skifter til eftermiddag. */
    fun loadTrain(force: Boolean = false) {
        val cached = train?.getOrNull()
        val sameHalf = cached?.morning == MitTog.isMorning(java.time.LocalDateTime.now())
        if (!force && now() - trainAt < 60 * 1000L && cached != null && sameHalf) return
        trainAt = now()
        viewModelScope.launch { train = runCatching { MitTog.status() } }
    }

    /** Slår en butik til eller fra i tilbudsforslagene (kun forældre). */
    fun setOfferStore(store: String, included: Boolean) {
        if (!isParent) return
        saveSettings { current ->
            val stores = if (included) (current.offerStores + store).distinct() else current.offerStores - store
            current.copy(offerStores = Offers.STORES.filter { it in stores })
        }
    }

    /** Flytter et kort op ([step] = -1) eller ned (+1) på forsiden for den valgte profil. */
    fun moveHomeCard(card: String, step: Int) {
        val profile = me.value ?: return
        val order = HomeCards.order(profile.cardOrder).toMutableList()
        val from = order.indexOf(card)
        val to = from + step
        if (from < 0 || to !in order.indices) return
        order.add(to, order.removeAt(from))
        put(Cols.profiles, profile.copy(cardOrder = order))
    }

    /** Slår et kort på forsiden til eller fra for den valgte profil. */
    fun setHomeCard(card: String, shown: Boolean) {
        val profile = me.value ?: return
        val cards = if (shown) (profile.homeCards + card).distinct() else profile.homeCards - card
        put(Cols.profiles, profile.copy(homeCards = cards))
    }

    // ---- Familiekalender: kopi til enheder uden adgang til Google-kalenderen ----

    /** Familieappens egen kalender (kun i appen). Alle ser den, kun forældre opretter og sletter. */
    val appEvents: StateFlow<List<AppEvent>> = observe(Cols.appEvents)

    fun saveAppEvent(event: AppEvent) {
        if (!isParent || event.title.isBlank() || event.date.isBlank()) return
        put(
            Cols.appEvents,
            event.copy(
                id = event.id.ifBlank { newId() },
                createdBy = event.createdBy.ifBlank { me.value?.id.orEmpty() },
                createdAt = if (event.createdAt == 0L) now() else event.createdAt,
            ),
        )
    }

    fun deleteAppEvent(event: AppEvent) {
        if (!isParent) return
        _store.value?.delete(Cols.appEvents, listOf(event.id))
    }

    val calendarMirror: StateFlow<List<MirroredEvent>> = observe(Cols.calendarEvents)
    val aulaReminderMirror: StateFlow<List<MirroredEvent>> = observe(Cols.aulaReminderEvents)

    /** Børnenes ugeplaner fra Aula. Gemmes i familiens data, så alle kan se dem i kalenderen. */
    val weekplans: StateFlow<List<dk.familieapp.data.Weekplan>> = observe(Cols.weekplans)

    private fun saveWeekplans(items: List<dk.familieapp.data.AulaItem>) {
        if (!isParent) return
        val store = _store.value ?: return
        val plans = dk.familieapp.data.AulaToCalendar.weekplans(items, now())
        if (plans.isNotEmpty()) store.save(Cols.weekplans, plans)
        // Ryd op i ugeplaner, der er mere end 8 uger gamle.
        val cutoff = java.time.LocalDate.now().minusWeeks(8).toString()
        val old = weekplans.value.filter { it.week < cutoff }.map { it.id }
        if (old.isNotEmpty()) store.delete(Cols.weekplans, old)
    }
    val calendarSync: StateFlow<CalendarSyncInfo?> = observe(Cols.calendarSync)
        .map { list -> list.firstOrNull { it.id == "main" } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private var lastMirrorSync = 0L

    /** Ændringer fra enheder uden adgang til Google-kalenderen, som venter på en forælders telefon. */
    val calendarRequests: StateFlow<List<CalendarRequest>> = observe(Cols.calendarRequests)

    fun requestCalendarChange(request: CalendarRequest) {
        put(Cols.calendarRequests, request.copy(id = newId(), createdBy = myId, createdAt = now()))
    }

    /**
     * Har denne telefon familiekalenderen, kopieres dens aftaler til familiens data,
     * så børnenes enheder kan læse dem. Højst hvert 10. minut, medmindre [force].
     */
    fun syncCalendar(force: Boolean = false) {
        val key = settings.value?.calendarKey.orEmpty()
        val aulaKey = settings.value?.aulaReminderKey.orEmpty()
        val scheduleKeys = settings.value?.aulaScheduleKeys.orEmpty()
        val store = _store.value ?: return
        if ((key.isBlank() && aulaKey.isBlank() && scheduleKeys.isEmpty()) || !session.firebaseEnabled) return
        if (!force && now() - lastMirrorSync < 10 * 60 * 1000L) return
        lastMirrorSync = now()
        val app = getApplication<Application>()
        viewModelScope.launch {
            runCatching {
                if (CalendarMirror.sync(app, store, key, aulaKey, scheduleKeys)) CalendarMirror.schedule(app)
            }
        }
    }

    // ---- Indkøbsliste (kun forældre må rette) ----

    /** Varer, som familien har flyttet til en anden afdeling. Valget huskes til næste gang. */
    val categoryOverrides: StateFlow<List<CategoryOverride>> = observe(Cols.categoryOverrides)

    private fun categoryFor(name: String): String =
        categoryOverrides.value.firstOrNull { ShoppingMerge.sameName(it.name, name) }?.category
            ?: Categories.of(name)

    /** Flytter varen til en anden afdeling og husker valget for varen. */
    fun moveToCategory(item: ShoppingItem, category: String) {
        if (!isParent) return
        put(Cols.shopping, item.copy(category = category))
        val id = item.name.trim().lowercase().replace('/', '_').ifBlank { "_" }
        put(Cols.categoryOverrides, CategoryOverride(id = id, name = item.name.trim(), category = category))
    }

    /** Tømmer hele indkøbslisten, også det der er i kurven. */
    fun clearShoppingList() {
        if (!isParent) return
        _store.value?.delete(Cols.shopping, shopping.value.map { it.id })
    }

    /** Lægger varer på listen og slår dem sammen med ens varer, der allerede står der. */
    private fun addToShopping(additions: List<Addition>): Int {
        if (!isParent) return 0
        var order = 0
        val changed = ShoppingMerge.merge(shopping.value, additions) { addition ->
            ShoppingItem(
                id = newId(),
                name = addition.name,
                amount = addition.amount,
                category = categoryFor(addition.name),
                sources = listOf(addition.source).filter { it.isNotBlank() },
                createdAt = now() + order++,
            )
        }
        _store.value?.save(Cols.shopping, changed)
        return additions.count { it.name.isNotBlank() }
    }

    fun addShoppingItem(name: String, amount: String) {
        if (name.isBlank()) return
        addToShopping(listOf(Addition(name.trim(), amount.trim())))
    }

    fun addIngredients(recipeName: String, ingredients: List<Ingredient>): Int =
        addToShopping(ingredients.map { Addition(it.name.trim(), it.amount.trim(), recipeName) })

    /** Lægger ingredienserne fra alle ugens planlagte opskrifter på listen. */
    fun addWeekIngredients(weekStart: LocalDate): Int {
        val dates = (0..6).map { weekStart.plusDays(it.toLong()).toString() }.toSet()
        val additions = meals.value
            .filter { it.date in dates && it.recipeId.isNotBlank() }
            .sortedBy { it.date }
            .flatMap { meal ->
                val recipe = recipes.value.firstOrNull { it.id == meal.recipeId }
                recipe?.ingredients?.map { Addition(it.name.trim(), it.amount.trim(), recipe.name) }.orEmpty()
            }
        return addToShopping(additions)
    }

    fun toggleShoppingItem(item: ShoppingItem) {
        if (!isParent) return
        val checked = !item.checked
        put(Cols.shopping, item.copy(checked = checked, checkedBy = if (checked) myId else ""))
    }

    fun clearCheckedItems() {
        if (!isParent) return
        _store.value?.delete(Cols.shopping, shopping.value.filter { it.checked }.map { it.id })
    }

    fun saveStaple(staple: Staple) {
        if (!isParent || staple.name.isBlank()) return
        put(Cols.staples, if (staple.id.isBlank()) staple.copy(id = newId()) else staple)
    }

    fun deleteStaple(id: String) {
        if (!isParent) return
        _store.value?.delete(Cols.staples, listOf(id))
    }

    /** Lægger de faste varer på ugens liste. Varer, der allerede står der, springes over. */
    fun addStaplesToShopping(): Int {
        val open = shopping.value.filter { !it.checked }
        val missing = staples.value.filter { staple -> open.none { ShoppingMerge.sameName(it.name, staple.name) } }
        return addToShopping(missing.map { Addition(it.name, it.amount, "Fast vare") })
    }

    // ---- Pligter ----

    fun saveChoreTemplate(template: ChoreTemplate) {
        if (!isParent || template.title.isBlank()) return
        put(Cols.choreTemplates, if (template.id.isBlank()) template.copy(id = newId(), createdAt = now()) else template)
    }

    fun deleteChoreTemplate(id: String) {
        if (!isParent) return
        _store.value?.delete(Cols.choreTemplates, listOf(id))
    }

    fun addAdHocChore(title: String, childId: String, date: LocalDate, reward: String) {
        if (!isParent || title.isBlank()) return
        put(
            Cols.chores,
            ChoreEntry(
                id = newId(),
                title = title.trim(),
                childId = childId,
                date = date.toString(),
                reward = reward.trim(),
                createdBy = myId,
                createdAt = now(),
            ),
        )
    }

    fun deleteChore(id: String) {
        if (!isParent) return
        _store.value?.delete(Cols.chores, listOf(id))
    }

    /** Barnet (eller en forælder) melder pligten udført. */
    fun markChoreDone(entry: ChoreEntry) {
        if (myId.isBlank()) return
        put(Cols.chores, entry.copy(status = CHORE_DONE, doneBy = myId, doneAt = now()))
    }

    fun undoChoreDone(entry: ChoreEntry) {
        if (entry.status == CHORE_APPROVED && !isParent) return
        put(Cols.chores, entry.copy(status = CHORE_OPEN, doneBy = "", doneAt = 0, approvedBy = "", approvedAt = 0))
    }

    /** En forælder bekræfter, at pligten er udført. */
    fun approveChore(entry: ChoreEntry) {
        if (!isParent) return
        put(Cols.chores, entry.copy(status = CHORE_APPROVED, approvedBy = myId, approvedAt = now()))
    }

    fun unapproveChore(entry: ChoreEntry) {
        if (!isParent) return
        val status = if (entry.doneBy.isNotBlank()) CHORE_DONE else CHORE_OPEN
        put(Cols.chores, entry.copy(status = status, approvedBy = "", approvedAt = 0))
    }

    /** En forælder markerer, at pligten ikke blev udført, også hvis barnet har meldt den udført. */
    fun markChoreMissed(entry: ChoreEntry) {
        if (!isParent) return
        put(Cols.chores, entry.copy(status = CHORE_MISSED, approvedBy = myId, approvedAt = now()))
    }
}
