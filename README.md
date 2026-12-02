# Familien

Android-app til familiens madplan, opskrifter og indkøb. Skrevet i Kotlin med Jetpack Compose.

## Hvad appen kan (version 0.42)

- **Profiler:** hver telefon eller tablet vælger en profil. Forældreprofiler kræver forælder-PIN. Avataren øverst fører til familie og indstillinger.
- **Madplan:** en eller flere retter pr. dag (fx små retter eller en dessert), uge for uge fra søndag til lørdag. Vælg fra opskrifterne eller skriv en ret selv. Byt to retter eller flyt en ret til en anden dag med pilene ved retten. Tryk på en ret uden opskrift for at importere eller skrive en, som så kobles til retten.
- **Forslag ud fra tilbud:** under Madplan foreslås aftensretter fra kartoteket med flest ingredienser på tilbud i de butikker, familien har valgt blandt Bilka, Rema 1000, Netto og Meny (via Tjek/eTilbudsavis, uofficielt API).
- **Opskrifter:** kartotek med ingredienser, fremgangsmåde og billede af retten, delt i aftensmad og desserter. Importér fra et link, del en side fra browseren til appen, eller skriv selv.
- **Indkøbsliste:** grupperet efter butiksafdeling. En vare kan flyttes til en anden afdeling, og valget huskes. Ens varer lægges sammen til én linje med summeret mængde og forkortede opskriftsnavne. Kun forældre kan rette listen.
- **Faste varer:** en redigerbar liste (morgenmad, madpakker), som lægges på ugens liste med ét tryk.
- **Kalender:** forældrene vælger én fælles Google-kalender. Appen viser dens aftaler og opretter nye aftaler direkte i den. Børnene behøver ingen Google-konto. Hver aftale kan angive, hvem den gælder for (gemt som en "Hvem:"-linje i aftalens beskrivelse). Faste aftaler (fx hver tirsdag) kan oprettes, og enkelte gange eller en hel periode kan aflyses. Aftaler kan vare flere dage, flyttes og slettes. Uge- og månedsvisning.
- **Forside:** hver profil vælger sine kort og deres rækkefølge: vejret i Hillerød morgen, middag og aften med regntidspunkt (Open-Meteo), S-tog linje A med forsinkelser, aflysninger og driftsmeddelelser (mittog.dk, uofficielt, kræver ingen nøgle): før kl. 12 fra Favrholm til Nørreport, derefter fra Nørreport til Favrholm sammen med seneste metro fra Christianshavn til hvert tog og metroens driftsstatus (m.dk, uofficielt), aftensmad, pligter, indkøbsliste, kalender og herrelandsholdets kommende kampe (ESPN, uofficielt API).
- **Aula (kun forældre, kun på den enkelte telefon):** log ind med MitID i appen og hent beskeder, opslag og ugeplaner (Min Uddannelse og Meebook) fra den seneste måned. Claude (Anthropics API, egen API-nøgle) kan læse teksterne og lave en huskeliste med datoer, fx guf til en fest, og hver ting (eller alle på én gang, uden dobbelte) kan gemmes i en Google-kalender, som forældrene har valgt til formålet. Den kalender vises for hele familien og spejles til børnenes enheder. Børnenes ugeplaner vises i en kasse nederst i kalenderen for den valgte uge og gemmes kun i appens data. Op til to skemakalendere fra Aulas kalendersynkronisering vælges for hele familien, vises hver for sig på hver dag hos forældrene og kan slås til og fra på hver telefon. En forælders telefon uden kalenderne viser en kopi fra den anden forælders telefon. Aula har intet officielt API: appen logger ind som Aulas egen app (samme metode som open source-projekterne aula og hass-aula) og kan holde op med at virke, når Aula ændrer noget.
- **Pligter:** faste pligter (barn og ugedage) og ad hoc-pligter med belønning. Barnet melder en pligt udført, en forælder bekræfter eller markerer den som ikke udført, og alle kan se hvem der gjorde hvad.

### Sådan virker kalenderen

Appen læser og skriver i Androids kalenderlager, som Google Kalender selv synkroniserer med Google. Der er derfor ingen Google-login eller Google Cloud-opsætning. Familiekalenderen skal være slået til i Google Kalender-appen på forældrenes telefoner, og en forælder skal have ret til at ændre i den for at oprette aftaler fra appen.

Enheder uden adgang til kalenderen (typisk børnenes) læser en kopi. Forældrenes telefoner lægger aftalerne fra en uge tilbage til 90 dage frem i familiens data, når appen åbnes og hvert kvarter i baggrunden. Børnene kan også oprette og ændre aftaler: ændringen gemmes i familiens data og udføres af en forælders telefon, når appen åbnes eller i baggrunden hvert kvarter.

### Profiler og sikkerhed

Begrænsningerne for børneprofiler (indkøbslisten, madplanen, bekræftelse af pligter) håndhæves i appen, ikke i databasen. Forælder-PIN gemmes som en hash i familiens data. Det er nok til at holde styr på hverdagen, men ikke en sikkerhedsgrænse over for et barn, der går målrettet efter at omgå den.

## Hent og installér appen

1. Åbn fanen **Actions** i repoet på GitHub, og vælg den seneste kørsel af "Byg app".
2. Hent filen `familieapp-debug` under **Artifacts**, og pak zip-filen ud.
3. Overfør `app-debug.apk` til telefonen, og åbn den. Android beder om lov til at installere fra en ukendt kilde.

Appen signeres med nøglen i `app/debug.keystore`, så en ny version kan installeres oven på den gamle.

## Byg selv

Åbn mappen i Android Studio, eller kør `./gradlew assembleDebug`. Kræver JDK 17.

## Slå deling til med Firebase

Uden Firebase gemmer appen kun på den enkelte telefon. Sådan deles data i familien:

1. Opret et projekt på <https://console.firebase.google.com>.
2. Tilføj en Android-app med pakkenavnet `dk.familieapp`.
3. Hent `google-services.json`, og læg den i mappen `app/` i repoet.
4. Slå **Authentication → Sign-in method → Anonymous** til.
5. Opret **Firestore Database** (produktionstilstand, fx `europe-west`).
6. Indsæt indholdet af `firestore.rules` under **Firestore → Rules**, og udgiv.

Når appen er bygget med filen, spørger den ved første start, om der skal oprettes en familie eller deltages med en familiekode. Koden findes under familien (tryk på din avatar øverst).

Data, der er gemt lokalt før Firebase blev slået til, flyttes ikke automatisk med.

## Opbygning

```
app/src/main/kotlin/dk/familieapp/
  data/   modeller, samlinger (Cols), FamilyStore (lokal og Firestore), opskriftsimport,
          sammenlægning af varer, pligtplan, kalender
  ui/     én fil pr. skærmområde, AppViewModel og AppRoot (navigation)
```

Et nyt modul tilføjes ved at lægge sine modeller i `Models.kt`, registrere en samling i `Cols`, lave en skærm i `ui/` og give den en rute i `AppRoot.kt`.

## Kendte begrænsninger

- Import læser schema.org/Recipe (JSON-LD eller microdata), WP Recipe Maker og Tasty Recipes. Ellers gætter appen ud fra sidens tekst: ingredienslister før en overskrift som "Sådan gør du" eller "Fremgangsmåde" og trinene efter den. Gættet kan kræve lidt oprydning.
- Butiksafdelingen gættes ud fra varens navn og kan ikke rettes i appen endnu.
- Login er anonymt pr. telefon. Afinstalleres appen, deltager man igen med familiekoden.
