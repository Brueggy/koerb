# Körb

**Supermarktpreise in Österreich vergleichen und beobachten — nach Bundesland.**

Körb is an Android app (iPhone later) that tracks supermarket prices in Austria. It runs entirely on the phone: no server, no account.

> **Status: early version for friends and family (see [PLAN.md](PLAN.md)).** It is unit-tested and has been tried on one phone (Pixel 8 Pro). Expect rough edges.

## What it does

- **Search** across the chains that have stores in your Bundesland. Only hits that contain every search word are shown (the shops' own searches add unrelated products); a chain without an exact hit offers its closest ones as "ähnlich", closed while another chain has the real one. Each chain's section can be collapsed, and products already in the basket stay visible when it is. Or sort all hits together by price or by Grundpreis (per kg or l).
- **Price comparison:** tap a product to see the same brand and product in every chain, cheapest first, like a price comparison site. Without a barcode Körb compares names, also where shops write them differently ("Monster Energy Ultra White" and "Monster Energy Ultra", "Barilla Fusilli" and "Barilla Classic Fusilli N°98"); unsure matches are marked.
- **Multi-buy deals** (1+1, 2+1, 2+2, "ab 2 Stk. je …", "2 um € 3") count as a price per item in every comparison, next to the single price.
- **Cheapest shop for the basket:** compares the whole basket in every chain, in the quantities you want, and names the cheapest one that has everything. Multi-buy deals count as soon as your quantity reaches them; if buying more would be cheaper, Körb says so. Ties, unsure matches and incomplete baskets are said as such.
- **Barcode scan:** scan a product with the camera (or type the number into the search) and compare its price at every chain (via [Open Food Facts](https://world.openfoodfacts.org)). No camera permission is needed, because Google's code scanner only hands the app the number.
- **Prices from a photo:** HOFER, Lidl and PENNY don't show everything they sell online. Take a photo of the receipt or the shelf label and Körb reads the real price from it, on the phone; the photo isn't sent anywhere and is deleted after reading. Only prices from Austria count: receipts that are recognisably from abroad are refused. Körb checks the lines against the receipt's total and asks you when they don't add up. New, not yet tried on a phone.
- **Korb (basket):** products you want to watch. Prices are checked daily at 07:15 (Vienna time) or on the first app open of the day. With products from several shops, chips filter the basket by shop, including its total and price history. Each product has a quantity, and removing one can be undone.
- **Price alarm:** "tell me when it costs at most € 1,49", per product, counting multi-buy deals by their price per item.
- **Sales of a brand:** the tab "Aktionen" follows a shop's own lines (BILLA Bio, Ja! Natürlich, SPAR Natur*pur, S-BUDGET, Zurück zum Ursprung, …) or any other brand you type in. Once a day Körb goes through the brand's products, lists everything on sale with the biggest reduction first, and tells you what is new.
- **All sales of a store:** the same tab can follow everything on sale at BILLA, SPAR (food and drinks), MPREIS, PENNY and Lidl (food and drinks). HOFER and dm have no such list that Körb knows of.
- **Pictures and shop links:** product pictures from the shops, and "Zum Shop" opens the product's page.
- **Notifications** when a price drops, rises, reaches your price alarm, or hits a new low ("Tiefstpreis seit einem Jahr"). If a shop doesn't answer the daily check, Korb says which prices may be old.
- **Price history:** the change against last week / month / year and the lowest price in each period, for every item **and for the whole basket**.
- **Older history:** prices from before an item was added come from the public [Heisse Preise](https://heisse-preise.io) archive. It is downloaded on the phone, only on Wi-Fi and at most once a day, and only the basket's history is kept. It goes back to 2017 for Billa and Spar, plus older data for dm, Hofer and MPreis. Lidl and Penny have no archive, so their history starts when the item goes into the basket.
- **Bundesland filter:** chains without stores in your Bundesland are hidden; Billa can use a specific store's prices.

## Shop connections (as of 24 Dec 2026)

| Chain | State |
|---|---|
| BILLA | ✅ works (search and product data checked against live responses) |
| SPAR | ✅ works again via the search API behind the SPAR app (checked against live responses) |
| HOFER | ✅ works via the product search behind hofer.at, which doesn't list everything the stores sell (Monster, for example): the rest only comes from photos of receipts or shelf labels. Upcoming Aktionsartikel show as "ab …" |
| PENNY | ✅ works (same shop API as Billa), but penny.at lists only about 450 products, mostly weekly offers. Körb remembers the normal prices they name, as for Lidl (256 are built in) |
| MPREIS | ✅ works, with barcodes; prices come from one reference store for now |
| dm | ✅ works, with barcodes, so scanned drugstore items match exactly |
| Sutterlüty (Vorarlberg) | ❌ shows no prices online |
| Lidl | ⚠️ works, but lidl.at lists only its weekly offers, not the regular range. Körb remembers the normal prices those offers name (77 earlier ones are built in) and shows them, with their date, as "derzeit nicht im Angebot" |

## Build

Requirements: JDK 17 and the Android SDK (`ANDROID_HOME`). Gradle downloads missing SDK platforms itself.

```bash
./gradlew :shared:testAndroidHostTest   # unit tests
./gradlew :androidApp:assembleDebug     # for development; APK -> androidApp/build/outputs/apk/debug/
./gradlew :androidApp:assembleRelease   # what gets published: 25 MB instead of 41; APK -> androidApp/build/outputs/apk/release/
```

Code layout and conventions are in [CLAUDE.md](CLAUDE.md). The plan, decisions, data sources and roadmap are in [PLAN.md](PLAN.md).

## Stack

Kotlin Multiplatform, Compose Multiplatform, Ktor, Room (KMP), kotlinx-datetime, WorkManager, Google code scanner, ML Kit text recognition (on the phone).

## Notes

- Private, non-commercial project. Not affiliated with any of the supermarket chains; their names are used only to say whose prices are shown.
- The app identifies itself honestly, waits at least one second between requests to the same shop, and only fetches what you search for or keep in your basket. Answers to a search are reused for 10 minutes, and a shop that refuses a request is left alone for at least 5 minutes. Followed brands and stores are gone through once a day, never beyond 8 result pages per search or 60 pages of a store's sales, and at most 5 brands per chain can be followed. Pictures are loaded only for products on screen, at most two at a time per server, and then kept on the phone.
- The endpoint research builds on the open-source project [Heisse Preise](https://github.com/badlogic/heissepreise).

## License

Free to use, change and share for **non-commercial** purposes (personal use, hobby projects, study, research, charities, schools, public institutions), under the [PolyForm Noncommercial License 1.0.0](LICENSE.md). Commercial use is not allowed without permission.

Required Notice: Copyright 2026 Brueggy (https://github.com/Brueggy/koerb)
