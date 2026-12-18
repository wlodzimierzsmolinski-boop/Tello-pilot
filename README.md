# Tello Pilot

Aplikacja na Androida (10 i nowsze, w tym 15/16+) do sterowania dronem **Ryze/DJI Tello** przez oficjalne Tello SDK.

## Funkcje
- dwa joysticki (tryb 2): lewy – góra/dół i obrót, prawy – przód/tył i boki
- START, LĄDUJ, awaryjne wyłączenie silników (przytrzymanie przycisku)
- podgląd z kamery na żywo (sprzętowe dekodowanie H.264, 960×720)
- zdjęcia → Galeria `Pictures/Tello`, nagrywanie filmów MP4 → `Movies/Tello`
- bateria, wysokość, czas lotu, siła sygnału Wi‑Fi
- przełącznik prędkości 30% / 60% / 100%

## Instalacja
Każdy push na `main` buduje APK w GitHub Actions i publikuje go w zakładce **Releases**.
Otwórz najnowszy release na telefonie, pobierz `TelloPilot-….apk` i zainstaluj
(Android zapyta o zgodę na instalację z nieznanego źródła).

## Jak to działa
- komendy UDP → `192.168.10.1:8889` (`command`, `streamon`, `takeoff`, `land`, `emergency`, `rc a b c d` co 50 ms)
- telemetria ← port 8890, wideo H.264 ← port 11111
- gniazda są przypinane do sieci Wi‑Fi drona (`Network.bindSocket`), więc aplikacja działa
  także przy włączonych danych komórkowych, gdy Android uznaje sieć drona za „bez internetu”.

## Klucz podpisu
`app/tellopilot.keystore` (hasło `android`) to klucz tylko do instalacji poza sklepem –
dzięki niemu kolejne wersje instalują się jako aktualizacje. Do Google Play potrzebny jest osobny, prywatny klucz.
