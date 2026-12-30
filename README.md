# Tellfit

[![Build Status](https://github.com/mogeldev/tellfit/actions/workflows/build.yml/badge.svg)](https://github.com/mogeldev/tellfit/actions/workflows/build.yml)

**Dein KI-Agent, der dich zum Bewegen bringt.**

**[⬇️ Neueste Version herunterladen](https://github.com/mogeldev/tellfit/releases/latest)** · Android 10 oder neuer

- 💬 **Chat:** Erzähl, was du gemacht hast („bin 30 Minuten gelaufen“), Tellfit trägt es ein, lobt und schlägt den nächsten machbaren Schritt vor
- ⏰ **Anstupser:** Zu deinen Zeiten meldet sich die KI von selbst per Benachrichtigung, passend zu dem, was du diese Woche schon geschafft hast. An deinen Einträgen darf sie dabei nichts ändern
- 🎭 **Persönlichkeit:** vom sachlichen Assistenten über Trainerin und guten Freund bis zu Yani
- 🏠 **Heute:** Wochenziel, das Training des Tages zum Abhaken und alles Geschaffte, auch ohne KI von Hand
- 🗺️ **Live-Tracking:** Gehen, Laufen, Wandern oder Radfahren mit GPS aufzeichnen: Karte, Strecke, Tempo, Schritte und Kalorien. Startet und endet nur, wenn du es antippst
- 👟 **Schrittzähler:** zählt auf Wunsch den ganzen Tag stromsparend im Hintergrund, mit Verlauf über 14 Tage
- 🏋️ **Fitness:** Trainingspläne mit eigenen Übungen, Ernährungstagebuch mit Strichcode-Scanner, Gewichtsverlauf mit Ziel
- ⭐ **Punkte:** Zeitverlauf nach Tagen und Wochen, Bestenliste deiner stärksten Wochen und Etappenziele
- ↩️ Rückgängig, 🌍 Deutsch oder Englisch, 💾 Backup

## Loslegen

APK laden, antippen und installieren. Beim ersten Start einen KI-Anbieter eintragen (Adresse und API-Key) und ein Modell wählen. Es geht jede OpenAI-kompatible Schnittstelle, auch ein eigener Server im WLAN. Danach unter „Heute“ einen Anstupser anlegen.

## Punkte

| Wofür | Punkte |
|---|---|
| Bewegung | 1 je Minute |
| Schritte | 1 je 100 |
| Tag mit Bewegung oder ab 5.000 Schritten | 10 |
| Dranbleiben | 2 mehr für jeden weiteren Tag in Folge, höchstens 10 |

Schritte zählen nicht doppelt: Von denen des Tages gehen die aus dem Live-Tracking ab, bei selbst eingetragenem Gehen, Laufen oder Wandern 100 je Minute. Abgehakte Übungen zählen als Bewegung. Steht im Plan keine Dauer, schätzt die App sie: zwei Minuten je Satz samt Pause, bei Sekunden-Übungen die Sekunden plus eine Minute Pause, sonst sechs Minuten je Kilometer. Eintragen lässt sich nur, was schon gemacht ist, keine Bewegung in der Zukunft. Essen und Gewicht geben keine Punkte. Gespeichert werden Punkte nicht, die App rechnet sie immer aus den Einträgen.

Die Bestenliste vergleicht nur deine eigenen Wochen miteinander. Die 21 Etappen gibt es für Punkte (100 bis 10.000), Tage in Folge (3 bis 30), Zeit (5 bis 100 Stunden), Schritte (10.000 bis 1 Million) und Strecke (10 bis 500 km). Sie stehen in `Points.kt`.

## Live-Tracking und Schritte

„Live tracken“ steht unter „Heute“. Die Aufzeichnung läuft auch bei ausgeschaltetem Bildschirm weiter, pausieren geht auch über die Benachrichtigung. Gespeichert zählt sie wie jede andere Bewegung.

Den Schrittzähler schaltest du ebenfalls unter „Heute“ ein und aus, am Anfang ist er aus. Das Zählen übernimmt der Sensor-Chip des Handys, die App holt den Stand im Hintergrund nur etwa alle fünf Minuten ab. Android verlangt dafür eine dauerhafte Benachrichtigung; in den Android-Einstellungen lässt sie sich ausblenden. Manche Handys beenden Apps trotzdem, um Strom zu sparen: Dann Tellfit unter „Heute“ davon ausnehmen.

Kalorien sind Schätzungen samt Ruheumsatz, aus Tempo, Dauer und deinem zuletzt eingetragenen Gewicht (ohne Eintrag 75 kg): Gehen und Laufen nach den Formeln des ACSM, Radfahren und Wandern nach dem Compendium of Physical Activities. Für Schritte gelten 0,7 m Schrittlänge und 5 km/h.

## Deine Daten

Einträge, Strecken und Chats liegen auf dem Handy. Ein Backup enthält alles unverschlüsselt, aber keine API-Keys. An den KI-Anbieter gehen die Chat-Nachrichten samt Fotos, das Gedächtnis und dein Stand (Minuten, Schritte, Punkte, Training des Tages und die letzten Bewegungen), auch bei jedem Anstupser. Ernährung und Gewicht nur, wenn die KI sie für eine Antwort liest. Aufgezeichnete Strecken gehen nie an die KI. Die Karte lädt ihre Bilder von [OpenStreetMap](https://www.openstreetmap.org): Der Dienst erfährt damit, welche Gegend du ansiehst. Bei der Lebensmittelsuche gehen Suchtext oder Strichcode an [Open Food Facts](https://openfoodfacts.org).

## Entwickeln

| Datei | Verantwortung |
|---|---|
| `Agent.kt` | Chats, Agent-Schleife, Tools, Persönlichkeiten, Anbieter |
| `Store.kt` | SQLite, Prüfung der Einträge, Rückgängig |
| `Movement.kt` | Wochenminuten, Serie, Training abhaken, Stand für die KI, nächster Anstupser |
| `Track.kt`, `TrackScreen.kt` | Live-Tracking, Kalorien, Oberfläche dazu und für die Schritte |
| `MapView.kt` | Karte aus OpenStreetMap-Kacheln |
| `Steps.kt` | Schrittzähler im Hintergrund |
| `Points.kt`, `PointsScreen.kt` | Punkte, Bestenliste, Zeitverlauf, Etappen |
| `FitnessScreen.kt` | Trainingspläne und Übungen |
| `Nutrition.kt`, `NutritionScreen.kt` | Ernährung, Open Food Facts, Gewicht |
| `Notify.kt` | Wecker, Anstupser, Benachrichtigungen, Vordergrunddienst |
| `MainActivity.kt` | Chat, Heute, Einstellungen (Compose) |

`./gradlew testDebugUnitTest` testet, `./gradlew assembleDebug` baut. Die Version steht in `app/build.gradle.kts` und in `APP` in `Agent.kt`. Für eine Release-APK nennt die Gradle-Eigenschaft `tellfit.keystore` (in `~/.gradle/gradle.properties`) eine Properties-Datei mit `storeFile`, `storePassword`, `keyAlias` und `keyPassword`.

## Lizenz

© 2026 [mogeldev](https://github.com/mogeldev), [PolyForm Strict License 1.0.0](LICENSE.md). Teile anderer Urheber: [NOTICE.md](NOTICE.md).
