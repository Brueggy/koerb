# Körb — supermarket price tracker for Austria

*Plan written 15 Dec 2026 (Phase 0). Each later phase should start a fresh Claude Code session that reads this file and `CLAUDE.md`.*

## 1. Decisions

| Topic | Decision |
|---|---|
| Platform | Android app now, iPhone later → **Kotlin Multiplatform**: shared data/logic/UI (Compose Multiplatform), platform code only for background scheduling and notifications |
| Audience | You + friends/family. APK sideload, no Play Store |
| Where prices come from | **On the phone, no server.** Each phone reads the chains' public web-shop APIs itself |
| When it refreshes | **Daily at 07:15 (Vienna time) or on the first app open of the day — whichever comes first**; plus a manual "Jetzt prüfen" button |
| Bundesland filter | **Both**: hide chains without stores in that Bundesland, *and* use store-level prices where a chain exposes them (Billa); otherwise the price is labelled "österreichweit" |
| Basket (Korb) | Add products to a basket; every refresh checks their prices |
| Notifications | Notify about price changes of basket items |
| Chains in v1 | **Billa, Spar, Lidl, Hofer** (Hofer still needs a working endpoint, see §3) |
| Which chains | **Every chain that still has stores** (your decision, 15.12.2026). A chain that blocks plain requests is fetched through a **hidden in-app browser (WebView)**; a chain without online prices is shown as present, without prices. Chains that no longer exist are not listed |
| Barcode scan | Scan a product with the camera and compare its price across the chains in your Bundesland (§4) |
| Price history | Per item **and for the whole basket**: change vs. last week / month / year, and the lowest price in each period (§6) |

Assumptions I made. Change them if they're wrong:
- UI is in German.
- A "day" for the first-open rule starts at **05:00**, so opening the app at 01:00 doesn't use up the morning check.
- One **bundled** notification per refresh, not one per product.
- Per basket item, the alert mode is one of: *any change* (default), *only drops*, or *below target price*.
- minSdk 26 (Android 8.0).

## 2. Existing tools and data

- **No official API.** Statistik Austria's *Preisradar* (Jan 2026) tracks about 100 products as aggregates, not per chain or store. The government's price-transparency database (announced for 2026) and the SPÖ proposal for daily price reporting to the BWB have produced no public data. If either becomes open data, it could replace most of the scraping, so it's worth watching.
- **Heisse Preise** (open source, MIT, github.com/badlogic/heissepreise) is our map of the endpoints. As of Feb 2026 only **Billa and Spar** still work. Lidl broke on 27.03.2025, dm on 29.07.2025, Penny on 14.10.2025 and Hofer on 10.11.2025.
- Commercial apps (Preisrunter, Pricy, Produktangel, supermarkt.at) and flyer apps (marktguru, wogibtswas) have **no Bundesland filter**, which leaves room for this app.

## 3. Data sources per chain

| Chain | Endpoint (from Heisse Preise) | Last known state | Price scope | Present in | Plan |
|---|---|---|---|---|---|
| BILLA / BILLA PLUS | `shop.billa.at/api/product-discovery/…` with optional `storeId`. **Search: `/products/search/{term}?page=&pageSize=`** (17.12.2026, the call the web shop's search box makes) | ✅ **Works**: category listing (15.12.2026) and search (17.12.2026) captured as test fixtures. Plain `/products` ignores any search parameter and returns the whole range sorted by SKU, which is why v0.1.0's search showed unrelated products. No GTINs. `storeId=00-10` returned 0 products (wrong ID or geo-check) | **Per store** (`storeId`) | all 9 | v1 |
| SPAR / EUROSPAR / INTERSPAR | Old FACT-Finder channel `search-spar.spar-ics.com/…/products_lmos_at` died in Sept 2026 (HTTP 400). **New: `api-scp.spar-ics.com/ecom/pw/v1/search/v1/search?query=&page=1&marketId=8999&hitsPerPage=`**, the search behind the SPAR app and spar.at's Produktwelt | ✅ **Works (17.12.2026)**, captured as a test fixture. No key, no browser check (spar.at itself sits behind Cloudflare, which Körb doesn't touch). `productId` = the old product number, so the archive history still matches. Multi-buy deals ("ab 2 Stk. je") are kept as text; weighed "1 KG" items sometimes carry a per-100 g price, which the adapter scales to per kg. No GTINs | National (`marketId` 8999); `marketId` per store possible later | all 9 | v1 |
| MPREIS | Old Algolia index `prod_mpreis_8450` is gone (403, 15.12.2026). **New (17.12.2026), the two calls mpreis.at makes:** search via Typesense `POST data-hub.mpreis.at/typesense-proxy/multi_search` (names, brand, GTIN, pack size, no prices), then `GET www.mpreis.at/api/products/prices?marketId=&productIds[]=…` | ✅ **Works (17.12.2026)**, both responses captured as test fixtures. Has GTINs. Multi-buy deals ("In der Menge billiger", from 2 items) are kept as text; one item costs the `original` price. The basket refresh needs a single prices request. Product page addresses not confirmed, so no link | Per store; Körb uses store 8450 for now | T, V, S, K, OÖ | v1 |
| PENNY | Old `penny.at/api/products` 404 since 14.10.2025. **New: `www.penny.at/api/product-discovery/products/search/{term}`**, the same REWE API as Billa | ✅ **Works (17.12.2026)**, captured as a test fixture; it showed the REWE promotion fields (`price.crossed`, `discountPercentage`, `validityEnd`, multi-buy `promotionType: FROM`), which Billa's parser now shares. penny.at lists only **about 450 products**, mostly weekly offers, so many searches find nothing. No GTINs | National | all 9 | v1 |
| LIDL | Old `lidl.at/p/api/gridboxes` broke on 27.03.2025. **New:** `www.lidl.at/q/api/search?q=…&assortment=AT&locale=de_AT&version=v2.0.0&fetchsize=…&offset=…`, products in `items[].gridbox.data`, GTIN in `gridbox.meta.ean` | ✅ **Works (17.12.2026)**, captured as a test fixture. But lidl.at lists **only weekly offers**, not the regular range: "milch" finds 2 items, both an offer starting days later (shown as not available until then). It answers 401 with an empty body when a request accepts only `application/json`; its own type is `application/mindshift.search+json;version=2`. The 401s of 17.12.2026 were this, not bot protection (it worked now and then because answers are cached for 5 minutes). Fixed on 22.12.2026: the adapter accepts any type | National | all 9 | v1; the regular range needs another source |
| HOFER | Old roksh.at shop service broke on 10.11.2025; Hofer closed its grocery delivery on 30.06.2026. hofer.at's pages sit behind Akamai (403 on 15.12.2026), which Körb doesn't touch. **New (17.12.2026): `asl.api.hofer.at/commerce/v3/product-search?q=&limit=&offset=&currency=EUR&serviceType=walk-in`**, the API behind hofer.at (same as Aldi Süd's) | ✅ **Works over plain HTTP with Körb's honest User-Agent (17.12.2026), no WebView needed**, captured as a test fixture. `limit` must be 12/16/24/30/32/48/60. Upcoming Aktionsartikel carry an `onSaleDate` (shown as not available until then). No GTINs | National | all 9 | v1 |
| dm | `product-search.services.dmtech.com/at/search/crawl?query=&pageSize=&searchType=product&type=search` | ✅ **Works (17.12.2026)**, captured as a test fixture, and every product has a **GTIN**, so scanned items match exactly. No promotion captured yet | National | all 9 | v1 |
| Gurkerl, BIPA, Müller | — | Unknown | — | delivery areas / all | v3 |
| Sutterlüty, ADEG, Nah&Frisch | No online prices known | — | — | V / all | Shown only as present, no prices |
| Unimarkt | — | **No longer exists:** stores went to Spar (23) and Rewe (~20) or closed by end of March 2026 | — | — | Not listed (its former stores are now Spar, Billa, Penny or ADEG) |

**Live test, 15.12.2026, from this Mac:** one tiny request per chain, using the old Heisse Preise addresses. Billa and dm answer; Spar, Penny, MPreis and the old Lidl address don't; Hofer's website blocks it.

**17.12.2026:** Spar's new search API and Billa's real search URL found (both now live fixtures). A test search for "Monster Energy Ultra White" finds the can at Billa (€ 1,69); Spar's search has 10 Monster products and not this one, and Lidl finds nothing. (That was read as "Spar doesn't stock it", which is wrong, see "Sold, but not found".)

**17.12.2026, later:** Penny, Hofer, MPreis and dm connected, and Lidl moved to its real field names; every chain that still exists now searches. Each adapter has a test against a captured live response, and one live search per chain through the app's own HTTP client worked. Released as 0.2.0. A failed shop request now shows a short German reason instead of Ktor's message with the whole URL.

**22.12.2026 (released as 0.3.1):** checked on a real phone (Pixel 8 Pro, Wi-Fi debugging): "milch" gets results from Billa, Spar, Hofer, Lidl and Penny.
- Fixed: the first search in 0.3.0 never finished (it scrolled a result list that wasn't on screen yet), Lidl's 401, offers that haven't started yet counting as the cheapest, other pack sizes being added to the basket total unconverted, and the keyboard staying open over the results.
- New: the basket can be filtered by chain (chips; the summary then covers that chain only).
- Tested on the phone with 0.3.1, no crashes: search, keyboard, basket filter, whole-basket comparison, price-change notification (with two saved prices changed on purpose), archive import, Bundesland, opening and cancelling the scanner. Not tested: scanning a real barcode, tapping the notification, a big basket.
- Hofer's API answered 403 (Akamai) to every request from the Mac that day, but works from the phone. Not worked around.
- The daily refresh ran on the phone every morning. Without the exact-alarm permission Android may run it up to an hour after 07:15 (07:22 that day).

**22.12.2026, round 1 (released in 0.4.0; tried on the phone on 23.12.2026):** six fixes from that phone test.
- Search, results, scroll position and an open comparison survive tab changes, rotation and leaving the app (`ui/ScreenModels.kt`, kept by `AppContainer`). Changing the Bundesland or store clears them.
- The back gesture goes from a comparison to the results, and from Korb / Einstellungen to Suche.
- Light and dark theme follow the phone; status bar icons match (they were white on white).
- `BasketVerdict` names ties, unsure matches and incomplete baskets instead of a false winner; the ★ needs at least two chains that sell the product today.
- `CachedSource` reuses search answers for 10 minutes and pauses a chain for 5–60 minutes after 401/403/429 (dm answered 429 once during the test). Price checks always ask the shop, and stop at the first refusal.
- Korb shows which chains didn't answer the last check and how old their prices are.

**Round 2 (22.12.2026, released in 0.4.0; tried on the phone on 23.12.2026):**
- **Price alarm** per product, with what else to report (every change, only drops, nothing). `AlertInput` checks the input.
- **Quantities** (1–99, database version 3, never released on its own: `basket_items.count`). `MultiBuy.total` is exact: 1+1 and "2 um € 3" only cover full sets, "ab 2 Stk je" covers every piece. The basket comparison ranks by what the wanted quantities cost, and mentions when more pieces would be cheaper. Until 0.3.1 it ranked by the deal's price per item even for a single piece. Changing a quantity re-uses the comparison without asking the shops.
- **Undo** after removing, with quantity and alarm.
- **Pictures** (Coil, `createImageClient`: two at a time per server, an hour's pause after a refusal) and **"Zum Shop"** links. The links are built from the shops' own data but haven't been opened on a phone; MPREIS has none.
- Checked without a phone: the screens were drawn on the Mac (Compose desktop, made-up shop answers) in light, dark, and narrow with 130 % text, and a version 2 database was upgraded with everything kept.

**Sales of followed brands, tab "Aktionen" (22.12.2026, released in 0.4.0; tried on the phone on 23.12.2026):**
- The user follows brands per chain (`SaleLine`): suggested own brands, or any typed name. The suggestions come from web searches, saved answers and general knowledge, not from the shops, and aren't complete.
- `SalesChecker` runs once a day after the price check (`SalesWork`), when brands were added, or on "Jetzt prüfen" (not within 10 minutes). It searches for the brand page by page (`ChainSource.searchPage`), keeps the brand's products, and stops at the first page without any, after 8 pages at the latest. If the brand has more, the screen says so. A second spelling is tried only when the first finds nothing.
- On sale = reduced, multi-buy deal or promotion text; everything at Lidl, whose site lists only weekly offers. Stored in `sale_lines` and `sale_offers` (database version 4). New sales are reported in one notification of their own channel, never on the first check.
- A refused or failed check keeps the last known sales and shows the reason.
- **To check on the phone:** what the shops' searches return for "SPAR Natur pur", "Ja Natürlich" and so on, how many pages that takes, and dm's page parameter `currentPage` (taken from its answer, never sent before).
- **Everything a store has on sale** (22.12.2026): `ChainSource.salesPage`, for shops with a list of it (`hasSalesList`); followed like a brand (`SaleLine.wholeStore`), at most 60 requests a day and shop. An empty list, or one without a single sale in it, counts as an error, so the last known sales stay. **On the phone on 23.12.2026** (Tirol) all five lists were complete: MPREIS 1686, SPAR 1502, BILLA 818, PENNY 430, Lidl 92; SPAR, Lidl and PENNY together took 62 s. With the user's OK the offers pages of BILLA, SPAR, HOFER and MPREIS were opened once each in Chrome on 22.12.2026, without any bot check; don't repeat that without need.
  - BILLA: `/aktionen` shows 13 departments, each asked for as `categories/{slug}/products` with `inPromotion=true&sortBy=relevance`: 907 offers, about 17 requests (`Departments`). 818 on the phone: the page counts products of two departments twice.
  - SPAR: the button "Im Angebot" adds `filter=inAngebot:true` to `…/search/v1/navigation?query=*&filter=pwCategoryIds:lebensmittel`: 905 offers in food. Drinks are asked for as `getraenke`, after that page's address. SPAR sends at most 32 per page whatever is asked for, so food (950) and drinks (552) take about 48 requests, by far the most of all shops; `paging.pageCount` says when it ends.
  - MPREIS: `/aktionen/aktuell/alle-produkte-in-aktion` filters the search by `product_store_data` (prices per store): 301 "1+1 gratis", 540 "In der Menge billiger", 845 "Preisgesenkt". The browser tool hides the filter's text, so ours is put together from the site's code; it returned exactly 301 + 540 + 845. The prices come along, about 7 requests. A pack's `packagingUnit` can be the size of a single can ("8x 0,25 Liter": 250 ml), then the name counts.
  - PENNY: the category `alle-angebote-99000000` ("Alle Angebote"), from the public project lukasstransky/preisvergleich-scraper (July 2026). It also holds the coming weeks and past offers, which `price.validityStart` / `validityEnd` tell apart. PENNY's searches now use the start date too, so next week's price no longer passes for today's. 100 of 430 offers have no old price and no promotion text, only an end date (shown as "bis 30.12."); "FROM 2" without a single price is shown as "ab 2 Stk je …", `loyalty` as "mit Kundenkarte …".
  - Lidl: the search without `q`, with `category.id=10068374` ("Essen & Trinken", the value in our own captured answer; two public projects send it like this). `price.packaging.text` is the size, `price.basePrice.text` the price per kilo (read the wrong way round until 23.12.2026). "Ab 4 Stk. je 250 ml (Einzeln = 1.59)": the big price only counts from 4 on. `supplementalDescription` can be HTML ("nur regional erhältlich").
- **Kinds of deals** learned from those pages, for searches and the basket too: BILLA's "ab 2 Flaschen" or "ab 3 Packungen" (only "Stk" was recognised before), full sets ("Bei 3 Packungen je", tag `pt-2plus1`, now "2+1 gratis"), weighed goods "ab 0.001 kg" (a plain reduction, shown at the full price before), and MPREIS's sets, all named "1+1 gratis".
- **Open:** all sales of HOFER and dm.
  - HOFER: `/angebote` lists the special buys by day (`/angebote/2026-12-22`), without a "statt" price on any product seen. The price cuts are on `/flugblatt/tiefpreis-aktionen`, which wasn't opened. The product search takes `categoryKey` (in the site's code), and "HOFER PREISWOCHEN" is category 1588161434751158, but it wasn't in the menu on 22.12.2026.
  - dm: no promotion seen in any answer.
  - Going through the whole range every day is out of the question.

**Round 3 (23.12.2026, released in 0.4.0):** closed basket cards that open on a tap (`BasketModel`), results sorted by price or Grundpreis across all shops (`ResultOrder`), and a menu for the Bundesland. Checked on the phone, together with rounds 1 and 2 (alarm, quantities, undo, pictures, daily check by hand, cheapest shop).

**The same product under another name (23.12.2026, released in 0.4.0):** "Monster Energy Ultra White" is just "Monster Energy Ultra" at MPREIS. `ProductName` turns brand and name into comparable words, `SameProduct` counts the differences; no difference is a sure match, a few on one side only are "unsicher", anything else is another product. The rules come from 474 real names (6 searches on the phone); sure matches among them rose from 244 to 491, and wrong ones like "Coca Cola" = "Coca Cola Cherry" or "Penne Rigate" = "Rigatoni" are gone. The examples are in `MatchingTest`.
- Sugar-free, light, caffeine-free, gluten-free, vegan and wholegrain never match the normal kind. Pasta numbers and fat percentages must agree.
- `KnownNames` holds what only fans know (so far Monster). Add facts there, not guesses.
- An offer for several kinds ("Coca-Cola, Fanta oder Sprite" at Lidl, "Original, Zero od. Fanta" at PENNY) matches each of them, always as unsure.
- A sure match with a barcode finds the same barcode elsewhere: Lidl's "BARILLA Sugo" is MPREIS's "Barilla Arrabbiata Sauce".
- A shop that answered with nothing, or only with other products of the brand, is asked once more for just the brand (not for store brands). dm answered 429 once during many searches in a row; Körb then pauses it, as planned.
- HOFER's search mixes in unrelated products, so it is asked for 60 hits instead of 30, still in one request.

**Sold, but not found (23.12.2026, released in 0.4.1):** the user bought Monster Ultra White at HOFER and says Lidl has it too; Körb showed three other cans at SPAR and "nichts gefunden" at HOFER and Lidl. A missing hit never proves that a shop doesn't sell something.
- **SPAR has the can, under a name that doesn't say so**: product 2020005440838 is "Monster Energy" + "Energy Drink zero sugar" (€ 1,69). Only its web address says "monster-energy-drink-ultra-white" (seen in the public catalogue of Lyzev/pricewatch, 23.12.2026). It was in the answer to "monster energy" all along, and Körb even took it for BILLA's "Green Zero". Now `ProductName.completed` takes the missing words from the address when the name only says what kind of thing it is, and "monster ultra white" is asked again as "monster energy" (`KnownNames.wholeRange`). Over SPAR's 43,699 products this changes four names, all rightly. Addresses can't be trusted in general: "Mezzo Mix zero" has "mezzo-mix-orange".
- A completed name isn't one that SPAR's search finds, so the daily check asks for the brand when the name finds nothing (`refreshQueries`).
- **HOFER**: not in its product search ("monster energy": 7 hits, none of them Monster), nor among the 6520 HOFER products of the archive (2023 to 2025), nor in another project's copy of 10.11.2026 (1233 products). Asking for one store (`servicePoint=A613`, tried through the phone on 23.12.2026) gives the same 7 hits.
- **Lidl**: lidl.at has a page for Monster, but only while it is on offer: € 0,84 instead of € 1,69 on 06.10.2026. On 23.12.2026, after the offer of 16.12. to 19.12., the page was 404 and its number found nothing in the search.
- **No source with HOFER's or Lidl's normal price found**: Preisrunter only has their offers, by its own account; marktguru is offers only; Open Food Facts' price collection has no Austrian price for the can. ROKSH delivers from HOFER, but has set its own prices since 01.07.2026; its product list (`shopservice.roksh.at`) answered the category "sport-energy-drinks" with nothing, which may just be the wrong name.
- **Searched again on 23.12.2026 for HOFER's regular prices, nothing usable found:** HOFER ended its delivery service on 30.06.2026. Produktangel reads the shops' own websites and says that HOFER lists only a small part of its range there (1291 products) and Lidl only offers. Pricy.at names both shops but not where its prices come from, and offers no interface. Preisrunter answers automated visits with 403 (leave it alone). Open Prices (Open Food Facts) has 29 prices from Austrian HOFER stores from the last 180 days, none of them Monster. So a HOFER price for the can only exists in the store: on the shelf and on the receipt.
- **Prices typed in by the user are not wanted** (decided 23.12.2026: only real shop prices). They were built in 248150b and taken out again; don't bring them back.
- A Lidl or PENNY offer named only after the brand ("MONSTER Energy Drink") shows as similar, because it usually means all kinds. With "versch. Sorten" in its name it also counts in the comparison, as unsure.
- Similar products stay closed while another shop has the real one (`closedAtFirst`), and HOFER, Lidl and PENNY say that they don't list everything online (`Chain.rangeNote`).
- Tried on the phone on 23.12.2026 with live answers: "monster ultra white" shows BILLA and SPAR at € 1,69 each, and nothing else at SPAR; the price check finds SPAR's can again.

**Lidl's and PENNY's normal prices, "derzeit nicht im Angebot" (23.12.2026, released in 0.4.1; tried on the phone on 24.12.2026):** many of their offers name the normal price ("statt € 1,69", or "Einzeln = 1.59" next to a multi-buy deal).
- `NormalPriceReader` reads both lists once a day after the price check, Lidl's usually in one request and PENNY's page by page (`SalesWork`), and keeps those prices with their date (table `normal_prices`, database version 5). If the user follows all offers of one of them, that check's answer is used instead. Prices in ordinary searches there are kept too. A shop that doesn't answer is left alone for an hour; prices not named again for 180 days are forgotten.
- When a product isn't on offer, search, comparison, basket comparison and scan use that price and say "derzeit nicht im Angebot · Normalpreis vom …" (`PriceScope.NormalPrice`). An announced offer doesn't count before it starts: "bald € 0,84 · in der Filiale von …".
- In the basket the normal price follows when the offer is over (after two checks without it, as for missing products), with one message: "Nicht mehr im Angebot".
- Lidl and PENNY say "derzeit nicht im Angebot" where nothing is found (`Chain.listsOnlyOffers`), HOFER and the others still "online nicht gefunden".
- Only prices that the shop calls its own: a manufacturer's recommended price is not one. It can't look back by itself.
- `KnownPrices` fills that gap for a new installation: 46 normal prices named earlier, with their dates. Monster at Lidl (€ 1,69, Lidl's page of 06.10.2026) and at PENNY (€ 1,69, quoted by sparhamster.at on 24.11.2026 for the offer until 02.12.), and 44 of Lidl's from a public project's copy of 10.11.2026, without fresh fruit and vegetables and regional products. A price that Körb reads itself replaces them, and they are forgotten after 180 days like the others. Only what the shop itself named belongs there.
- An offer for all kinds of the brand ("MONSTER Energy Drink versch. Sorten") is now a hit for "monster ultra white" instead of a similar product, unless the shop has something closer (`RelevanceSplit.allKinds`).
- Fixed on the way: some multi-buy deals have their single price in another field, so Körb showed the deal's price as the price of one ("Ab 3 Stk. je 125 g", € 0,65 instead of € 0,75). "Verschiedene Sorten" is now part of an offer's name, so it can match every kind, as unsure.
- **Offers only for Lidl Plus users** (28 of 246 in the copy of 10.11.2026) have no ordinary price in the answer. They now show, marked "nur mit Lidl Plus". Where they name the single price ("Einzeln = 2.99"), that is the price, because everyone pays it. The struck-through price there can be the manufacturer's without saying so, so it isn't used.
- **The usual pack next to a bigger one on offer** ("Sortimentsprodukt: 10 Stk. = 2.66") becomes a normal price of its own. It is never counted as an offer.
- Tried on the phone on 24.12.2026 with live answers: both lists were read (31 normal prices from Lidl, 206 from PENNY), a version 4 database was upgraded, and "monster ultra white" shows € 1,69 at BILLA, SPAR, Lidl and PENNY, in the search, the comparison and the basket comparison. The message when an offer ends, and what happens in the basket then, haven't been seen on a phone.
- A normal price older than 90 days says "kann sich geändert haben" (24.12.2026): of HOFER's last known prices only 71 to 81 % were still right after that time.

**What each shop still got wrong (24.12.2026, released in 0.5.0, partly tried on a phone):** found by going through saved answers: SPAR's food and drinks, HOFER's range and Lidl's offers of 10.11.2026, the lists the phone read on 23. and 24.12., and dm's names in the price archive. Nothing was asked of the shops, except three requests to Lidl's app catalogue (below). The tests are in `ShopFixesTest` and `AllStoresTest`.
- **SPAR:** prices per 100 g count per kilo also when the name gives another size; "3.000 ML" is 3 l but "5.500 ML" of lip balm 5,5 ml, by SPAR's own price per litre; crates count all their bottles ("ab 40 Stk." is two crates of 20); "2 + 1 GRATIS"; `basePrice` is an old price only next to one of the reduction flags, which all 1,628 real reductions have; till names ("Niem. Schwedenbomben") are completed from the web address.
- **HOFER:** `price.amount` is per kilo for goods with a `weightType` other than 0, and `amountRelevant` just one typical pack (Schweinefilet: € 12,99/kg, shown as € 6,50 before). "87 pro Stück" are 87 pieces. Products only in the online shop (`isDropship`, 82 of 1233) are left out. "Tiefpreisaktion" and "Dauerhaft günstiger" show as offers. The department helps the search ("käse" finds "Gouda"), and up to two more result pages are read while they still fit.
- **MPREIS:** goods with a price per kilo no longer count as the small pack in their name; the second name (`description`) helps the search.
- **PENNY:** the brand goes in front of the name, because "Classic" alone is Nescafe. Where only "ab 24 Stk je € 0,24" is known, Körb counts 24 (`MultiBuy.singlePriceUnknown`), or uses the single price it remembers. An offer that has ended leaves its normal price instead of staying the current one. A card offer names the normal price. "0.25 ml" is a quarter of a litre.
- **Lidl:** what everyone pays next to a Lidl Plus offer is in `regionsPrices`, so 26 of 28 such offers now show that price and "mit Lidl Plus € 0,49". Offers say until when they run, and leave the basket the day after (`Offer.validUntil`, database version 6) instead of after two checks. Lidl gives one product several numbers and one number to several sizes: the barcode or name and the size decide.
- **dm:** "50 St" and "20 Btl" weren't read as a size, a third of its products.
- **BILLA:** the archive has the price each of a running deal, so 1+1 offers lost their history; now they keep it, without the days of the deal.
- **All:** other words for the same thing (Klopapier, Hackfleisch, Nudeln, Erdäpfel), plurals and spellings; a size in the search only sorts; a hit of unknown size that looks far too cheap gets no ★; when a shop's size is corrected, that isn't reported as a price rise.
- `KnownPrices` now has 77 Lidl and 256 PENNY prices; the new ones were compared by a script with what the shops had answered. Without fresh fruit and vegetables.
- **Left:** HOFER's "Alle Aktionen" would mean reading its whole range every day (about 21 requests), against the rule above: **ask first**. Tins at SPAR and MPREIS are priced by drained weight, Körb by the full one. BILLA's crate of Franziskaner has the size of one bottle. Sutterlüty still shows no prices online.

**A smaller app (25.12.2026, released in 0.5.1):** the published APK is now the release build, shrunk by R8: 25 MB instead of 41, nearly all of the rest is ML Kit's text recognition for two processor types (18 MB, of which 8 MB for 32-bit phones). Names are kept, so crash reports stay readable. AGP 9 drops the constructors of classes a library only "keeps", which broke ML Kit's start; `proguard-rules.pro` has the missing rule. Checked on the Pixel 8 Pro as a separate copy of the app: text recognition (a receipt drawn in memory), search, comparison, basket, price check, history import. Updating 0.5.0 to it keeps the settings (the basket was empty). Not checked: a real photo, the barcode scanner, a 32-bit phone.

**Prices from photos (24.12.2026, released in 0.5.0, not tried with a real photo on a phone):** wanted by the user for what HOFER, Lidl and PENNY don't show online. "Preis vom Foto" takes a photo of a receipt or shelf label, or one from the gallery; Android's text recognition reads it on the phone (ML Kit with its model in the app: the APK grows from 23 to 41 MB) and the photo is deleted. The logic is in `receipt/`.
- **Only prices that were read, never typed in.** If the lines add up to the receipt's total, they count as proven; otherwise each price has to be compared with the photo and confirmed. A price can only be accepted or rejected.
- The user picks the product once per name on the receipt; next time Körb knows it (`confirmed_names`). The prices (`seen_prices`) show their day ("Kassenbon vom 22.12.2026") and count in search, comparison, basket and scan.
- Text recognition on the Mac, public photos: 28 receipts (21 HOFER, 7 Lidl) with 440 of 464 lines right, 5 wrong prices, none of them among the 75 proven ones; 25 labels with 22 right, 3 refused, none wrong.
- **Austria only** (user, 24.12.2026): prices from other countries never count, because Austria is more expensive. Every shop address is the Austrian one, the archive's foreign shops are skipped, and `KnownPrices` comes from Austrian sources. Lidl and PENNY print almost the same receipts abroad, so `ReceiptCountry` refuses those with foreign tax numbers, rates, codes or currencies. A cut-off photo or a shelf label may show nothing of that; then only the hint on the screen helps.
- ML Kit works on the phone, but reports usage and performance figures to Google (its terms); never the photo or its text.
- **To check on the phone:** Android's own text recognition, the camera, and a PENNY receipt, of which there was none.

**Six ways to a price for everything HOFER, Lidl and PENNY sell (looked into on 23./24.12.2026, from public pages, saved copies and other projects' code; nothing was sent to the shops, except the three requests below):**
- **The shops' own services.** The catalogue behind the Lidl Plus app (`product-catalog.lidlplus.com`) gives the whole range of one store with prices, as [another project](https://github.com/madgIitch/What-s-in-my-fridge-/blob/main/docs/lidl_catalog_api_research.md) describes it for Spain. Asked three times on 24.12.2026 with the user's yes: **it has nothing for Austria** (empty answers, 204). Don't ask again. HOFER's site lists about 1,230 to 1,280 products. PENNY's list of its whole range (`penny.at/api/products`) has been gone since 14.10.2025; its site shows mostly offers.
- **Flyers.** The normal price is printed next to 15 of 25 HOFER offers and could be read from the pictures. Still only for products on offer, and the flyer sites' terms are unclear or forbid it (marktguru §4e): ask first.
- **Open and official data.** Nothing from the last 12 months for the seven branded test products. Open Prices (Open Food Facts) would suit as a place to share receipt prices among users.
- **Price services and delivery.** None has normal prices of all three. foodora lists PENNY's but turns bots away: only with its permission.
- **Calculating prices.** Not good enough to pass for real prices, so not built. It did show how fast a known price gets old, see above.
- **Photos of receipts and shelf labels.** The only way that covers everything the stores sell. Built, see above; the first prototype is on branch `receipt-scan`.

**A look through the whole app (27.12.2026, released in 0.6.0):** found by reading all of the code, fixed with tests (`RobustnessTest`), screens drawn on the Mac.
- **Search:** every shop shows up as soon as it answers, instead of after the slowest one (up to 20 s); "Es fehlt noch: …" names the rest. It goes on while a comparison is open. The work is off the main thread.
- **Daily check:** shops are asked side by side. If some don't answer, only what's missing is asked for again after 1, 2 and 4 minutes (until now: not before the next day, unless every shop failed). A search no longer waits for a running check. "Jetzt prüfen" shows that it runs, starts at once even while a second attempt is waiting, and says when there's no connection.
- **Phone clock set back:** requests, the daily check and the archive import no longer stop until the old time is reached again.
- **Barcode:** when the scanner can't open (still loading, no Play services), the app says so. A barcode number typed into the search is looked up like a scanned one. Scans count multi-buy deals and show ties, like the other comparisons.
- **Permissions:** Korb and Einstellungen say when notifications are off, and Einstellungen when Android may delay 07:15, each with a button to the phone's setting.
- **Notifications** open Korb or Aktionen, not the search.
- **Einstellungen:** the field for a BILLA store number is gone, because no working number is known and a wrong one finds nothing; a number entered earlier can be removed. "Jetzt laden" is only active when there's something to load.
- **Small things:** "3 x 0,2 l" was shown as 600,0000000000001 ml; "österreichweit" on every card is gone, and MPREIS says that prices can differ between its stores.

**New look and a check for new versions (31.12.2026, released in 0.6.0):** green, line icons and plain lists (rules in `CLAUDE.md`), and a notice when GitHub has a newer version (`UpdateChecker.kt`). Tried on the Pixel 8 Pro with the release build: updating from 0.5.1 (basket and settings kept), search, comparison, basket comparison, and the notice with GitHub's real answer (a test copy that called itself 0.5.0). Not tried: the scanner, a real photo, followed offers in the new look, a big basket, a 32-bit phone.

**Later:** comparing a product from a photo, without its barcode. The shared part (photo text → search, close matches, tests) is parked on branch `photo-scan`; its commit message lists what's left (ML Kit text recognition on Android, the "Foto" button).

How the app behaves toward the chains:
- It identifies itself honestly in the User-Agent.
- It only searches when you search, and the refresh only fetches basket items.
- It waits at least 1 s between requests to the same chain.
- It backs off when requests fail.

Expect roughly 20–100 requests per phone per day.

## 4. Bundesland logic

- You pick a Bundesland in Einstellungen (later during onboarding).
- **Chain visibility:** a chain is shown only if `Chain.presence` contains the Bundesland.
- **Price scope:**
  - **Billa:** a reference store per Bundesland. Default is a store in the Landeshauptstadt, and you can pick your own store. This needs Billa's store-list endpoint (Phase 1).
  - **Every other chain:** national price, labelled "österreichweit".
- **Basket comparison** only uses chains that are visible in your Bundesland.
- A price that isn't the same everywhere says so, e.g. "Filiale Graz Annenstraße" or "kann je Filiale abweichen".

### Barcode scan and price comparison

1. In *Suche*, tap the barcode icon beside the search field. Google's code scanner (Play services) reads EAN-13/EAN-8/UPC. It needs **no camera permission**, because the app never sees the camera image, only the number.
2. **Open Food Facts** (free, open database) turns the barcode into brand, name and pack size. Only the barcode is sent. If it doesn't know the product, the app searches the chains for the barcode itself.
3. Every chain visible in your Bundesland is searched for "brand + name". `ProductMatcher` picks the best hit per chain:
   - same GTIN → certain match (dm publishes GTINs; Billa's product list, Lidl and Hofer don't);
   - otherwise word overlap of brand and name, plus a bonus for same brand and same pack size (±3 %), minus a penalty for a different size;
   - below 35 % it says "Kein passendes Produkt gefunden" instead of guessing.
4. The result shows one card per chain with a match score and up to two "ähnlich" alternatives (e.g. the chain's own brand). **★ am günstigsten** compares the price per kg / l / Stk, so a bigger pack isn't penalised. Each card has "+ Korb".

The number can also be typed into the search field (for phones without Play services). Still open: remembering which chain product you confirmed for a barcode, so that the next scan is exact.

## 5. Architecture

```
shared/            Kotlin Multiplatform (Android + iOS)
  model/           Bundesland, Chain, Product, Offer, Cents, Quantity (+ parser)
  sources/         ChainSource interface, BillaSource, SparSource, LidlSource, polite HTTP client
  data/            Room KMP database (bundled SQLite), KoerbRepository
  alerts/          PriceChangeDetector, NotificationComposer   (pure, unit-tested)
  refresh/         RefreshPolicy (07:15 / first open), BasketRefresher
  history/         week / month / year comparison and lowest price, per item and per basket (pure)
  scan/            Open Food Facts lookup, ProductMatcher, ScanCompareService
  receipt/         prices from photos of receipts and shelf labels (pure)
  ui/              Compose Multiplatform: Suche (+ scan), Korb, Einstellungen
androidApp/        Activity, exact alarm → WorkManager, notifications, boot receiver, barcode scanner
iosApp/            later: SwiftUI host, BGAppRefreshTask, UNUserNotificationCenter
```

Stack: Kotlin 2.5, AGP 9.5 (Android-KMP library plugin), Compose Multiplatform 1.13, Ktor 3.6, kotlinx.serialization / datetime, Room 2.8 KMP, WorkManager 2.12.

Database tables:
- `products`: one row per chain product (key `BILLA:<sku>`), with name, brand, package size, GTIN, URLs.
- `price_observations`: a new row only when price, promo, availability or scope changes. Otherwise `lastSeenAt` is updated, which keeps the database tiny and the history exact.
- `basket_items`: alert mode, target price, last notified price, and a miss counter (one failed lookup doesn't count as "unavailable").
- `settings`: key/value pairs (Bundesland, store IDs, last refresh).

## 6. Refresh and notifications

How a refresh runs on Android:
1. An alarm is set for the next **07:15 Europe/Vienna**. If the user allowed "Alarms & reminders" (Android 12+), it uses `setExactAndAllowWhileIdle`, which runs even in Doze. Otherwise it uses the inexact `setAndAllowWhileIdle`.
2. The alarm starts an **expedited WorkManager job** that requires a network connection. The job runs `BasketRefresher.refresh()`.
3. **When the app opens:** if there has been no successful refresh since today 05:00, the same job runs.
4. The next alarm is scheduled after every run, and again after a reboot, a time or time-zone change, or an app update.
5. If one chain fails, the other chains still refresh. If every chain fails, the job retries up to 3 times with backoff.

What gets reported for each basket item (comparing the last known price with the new one):

| Change | Reported when |
|---|---|
| Price dropped ↓ | Modes *any* and *only drops* |
| Price rose ↑ | Mode *any* only |
| Target price reached 🎯 | When the price crosses the target, or the product comes back at that price; replaces "dropped" / "available again". A multi-buy deal counts with its price per item, and the text says from how many pieces |
| No longer available / available again | Mode *any* only. "Unavailable" needs **2 misses in a row** |

The tracked price is what one unit costs **without conditions**. Conditional offers (ab 2 Stück, jö-Bonus, Pickerl) are shown as text and never used as the price. Only comparisons, quantities in the basket and the price alarm count multi-buy deals.

Notifications:
- **One bundled notification per run**, e.g. "3 Preisänderungen in deinem Korb" with lines like "↓ Vollmilch 1 l · BILLA € 1,59 (vorher € 1,79)". Tapping it opens the app.
- Two channels: "Preisänderungen" (default importance) and "Aktualisierung" (low, for the background job).

### Price history: week / month / year

The app's own price history (one row per change) gives, for every basket item and each of *Woche*, *Monat* and *Jahr*:
- **Change:** today's price minus the price that applied 7 days / 1 month / 1 year ago (calendar, Vienna time).
- **Lowest:** the lowest purchasable price within the period, today included.

More rules:

- **History starts when you add a product.** Until a period is fully covered, the change shows "–" and the lowest price is marked "seit <date>".
- **Only the current price scope counts.** After switching from the online price to a Billa store, the old online prices aren't compared.
- **Whole basket ("Korb gesamt")** works like a small price index. For each period the basket is compared only over the items that already had a price back then and can be bought today, shown as "2/3 Artikel", so adding a product never looks like a price rise. The basket's lowest total is the minimum of that same set's sum over the period. Items that are briefly unavailable keep their last price.
- **New lows:** "⬇ Tiefstpreis seit einem Jahr" (per item) and "⬇ Günstigster Korb seit einem Monat" (basket) only appear for periods the history fully covers. A price-drop notification gets the same note, e.g. "↓ Vollmilch … · Tiefstpreis seit einem Jahr".
- The logic lives in `history/PriceStatistics.kt`, is pure, and is unit-tested. Phase 2 adds a chart on a product detail screen.

### Older history: the Heisse Preise archive (checked 15.12.2026)

Heisse Preise publishes its whole database every day as a GitHub release (`falknerdominik/heisse-preise-data`, `latest-canonical.tar.gz`). The archive is 17.7 MB to download and holds a 218 MB JSON array, one entry per product: `{store, id, name, price, priceHistory: [{date, price}], unavailable, …}`, prices in euros, newest first.

| Chain | Products | History | Usable for Körb |
|---|---|---|---|
| BILLA | 20,051 (10,662 available) | **2017-04 → 14.12.2026, still daily** | ✅ IDs = our `sku`. Checked: live prices of 3 products match the archive exactly. Up to 141 changes per product |
| SPAR | 33,194 | 2017-04 → **27.09.2026** (stopped when Spar renamed its search) | ✅ up to Sept 2026. IDs = `product-number`, same as `SparSource` |
| HOFER | 6,520 | 2023-05 → 07.11.2025 | ⚠️ old shop IDs; would need name matching to today's products |
| dm | 34,455 | 2023-05 → 29.07.2025 | ⚠️ IDs are GTINs, so matching is exact, but the data stops mid-2025 |
| MPREIS / BIPA / Müller | | ends 2023–2025 | old only |
| LIDL, PENNY | — | not in the archive | ❌ |

A Billa-and-Spar-only extract (`id → [[date, cents]…]`) is about 1.4 MB + 1.0 MB gzipped.

**The import (built 15.12.2026, decided: on the phone):**
- **When:** an Android WorkManager job, only on Wi-Fi, with the battery not low and enough storage. It runs at most once a day (after a failure: an hour later), and only when basket products of chains the archive covers have never been looked up. It is checked on app open, after the daily refresh and after "+ Korb". Einstellungen has a "Jetzt laden" button.
- **How** (`history/`): `HistoryImporter` downloads to the cache folder. `HeissePreiseArchive` streams gzip → tar → JSON array item by item, defensively; one broken item doesn't stop it. The file is deleted afterwards. The whole archive (277,133 items) takes 2.1 s on a Mac JVM; a phone will be slower but well within WorkManager's 10 minutes.
- **Matching, for every chain** (`ArchiveMatcher`):
  - BILLA and SPAR only by their own product numbers.
  - dm (and any product with a known barcode) by GTIN.
  - HOFER, MPREIS and every other chain by same chain, nearly the same name and the same pack size; without a known size the names must be almost equal.
  - A match is dropped if its newest price is less than half or more than double Körb's price, which catches per-kg vs. per-pack mix-ups.
  - Checked against the real archive: Bresso (Billa, 141 points since 2017), a Spar gin (id), dm eye pads (GTIN) and Hofer garlic 400 g (name) all match, and a Lidl product correctly doesn't.
- **Lidl, Penny, Sutterlüty:** no public history found (Heisse Preise dropped Lidl and Penny; the Internet Archive has only scattered Lidl product pages and no Penny prices). Their history starts the day the product goes into the basket. They are looked up again with the next download after 30 days, in case the archive gains them.
- **Storage:** DB version 2 (AutoMigration) adds `imported_prices(productKey, epochDay, priceCents)` and `history_imports` (one row per product looked up, matched or not, with the match kind, the archive's name and the chain's last archive day). Körb's own observations stay untouched.
- **Statistics:** `HistoryMerge` uses archive points only before Körb's own first price. If the archive stopped tracking the chain more than 3 days before that (Spar: 27.09.2026), the stretch in between is a gap.
  - A period that starts in a gap gets no "then" price.
  - A period that contains a gap isn't "full", so no "Tiefstpreis seit einem Jahr".
  - Items with a gap are left out of the basket comparison for that period.
- **Labels:** each basket item says "Verlauf ab … von Heisse Preise (bis …)". Name matches also show the archive's product name, so the user can check it. Einstellungen shows the last load, how many items have history, the archive's reach per chain, and which chains have none.
- **Safety:** imported points never trigger notifications. They only feed the statistics, including "Tiefstpreis seit …".
- **Not chosen:** a daily GitHub Action that builds a small per-chain extract (about 1.4 MB instead of 17.7 MB). It would be smaller and faster, but it republishes the shops' price data publicly (see the EU database-right risk in §7).

**iPhone (later):** iOS doesn't allow a guaranteed background run at 07:15. `BGAppRefreshTask` runs when iOS decides, and the first-open refresh covers the rest. An exact 07:15 alert on iPhone would need a server sending push notifications.

## 7. Risks

| Risk | Mitigation |
|---|---|
| Chain APIs change (Heisse Preise saw about 4 breakages a year) | Each chain has its own adapter with fixture tests. A remote-config JSON on GitHub (Phase 5) holds endpoints and parameters, so many fixes don't need a new APK. A per-chain status badge shows stale data |
| Billa blocks non-Austrian IPs | Phones in Austria fetch fine. A friend abroad gets stale Billa prices, shown as such |
| Bot protection on Hofer/Lidl | Investigated in Phase 1. Fallback: fetch through a hidden WebView, i.e. a real browser engine loading the public page. It is slower (a few seconds per page) and more fragile than an API, and it still leans on the site's terms of use (see next row). No existing chain is dropped; at worst a chain shows "Preise derzeit nicht verfügbar" |
| Scan finds the wrong product | Matches below 35 % are not shown; the score is visible on every card; Phase 2 remembers confirmed matches |
| Terms of use / EU database right | Private, non-commercial, small volume, and no data sets are passed on. *Not legal advice.* Check again before any public release |
| Matching the same product across chains | GTIN where a chain provides it, otherwise name + brand + size matching (already used by the scan). Phase 4 turns it into a whole-basket comparison |
| Doze delays the 07:15 run | Exact-alarm permission plus expedited work, with the first-open refresh as a backstop |

## 8. Phases and which model to use

| Model | API price (per million tokens, input / output) | Use it for |
|---|---|---|
| **Claude Opus 5.5** | $4 / $20 | Design, reverse-engineering unknown APIs, hard debugging, fiddly build setup |
| **Claude Sonnet 5.5** | $2 / $10 | Feature work from a clear spec (screens, adapters from captured fixtures, CI) |
| Claude Haiku 5.5 | $0.10 / $0.50 | Tiny mechanical chores. Good as a subagent for skimming large JSON dumps |
| Claude Fable 5.2 | $8 / $40 | Not needed here. Only if Opus gets stuck on something hard |

On a Claude subscription, Sonnet stretches your usage limits roughly twice as far as Opus.

| Phase | Work | Model (effort) | Why | Done when |
|---|---|---|---|---|
| **0** ✅ | Research, decisions, this plan, a KMP project that builds, core logic plus tests, scheduling and notification code, Billa/Spar/Lidl adapters (unverified), barcode scan and compare | Opus 5.5 (xhigh) — this session | Architecture and the AGP 9 / KMP / Room build setup | APK builds, tests pass |
| **1** | ~~Fix Spar~~ ✅ and ~~Billa search~~ ✅ (17.12.2026). Test Lidl `/q/api/search` live and save a real JSON fixture. Find Billa's **store-list** endpoint and how `storeId` changes prices by Bundesland. **Get Hofer working** (Aldi Süd API lead or embedded page data first; otherwise a hidden-WebView fetcher, which needs an Android `WebView` and later an iOS `WKWebView` implementation behind a shared interface). Fix the adapters. Check Open Food Facts coverage for Austrian EANs | **Opus 5.5 (xhigh)** | Reverse-engineering with unknowns, Hofer is the hardest | Search, scan and refresh work for all 4 chains on a real phone in Austria |
| **2** | Screens: product detail with a **price-history chart**, Korb with alert mode and target price, Einstellungen (Bundesland, Billa store picker, exact-alarm permission), onboarding, manual EAN entry and remembered scan matches, DB tests | **Sonnet 5.5 (high)** | Well-specified Compose work on the existing architecture | You use it daily |
| **3** | More chains: dm (already answers, has GTINs), then rediscover Penny and MPreis by inspecting network traffic in the browser. One adapter plus fixture tests per chain. No existing chain is dropped | Discovery: **Opus 5.5 (xhigh)**. Adapters: **Sonnet 5.5 (high)** | Discovery is detective work; adapters are mechanical once a fixture exists | Every chain in the list has prices, or a documented reason why not yet |
| **4** | Basket comparison: reuse `ProductMatcher` to find each basket item at the other chains, and show which chain is cheapest for your whole basket in your Bundesland. Tune the matching weights with real data | **Opus 5.5 (high)** designs the rules → **Sonnet 5.5** implements them | Matching rules need judgment | The basket shows a total per chain |
| **5** | Release to friends: signing key, GitHub Actions APK build, GitHub Releases plus **Obtainium** for auto-updates, remote-config JSON | **Sonnet 5.5 (medium)** | Standard setup | Friends install and get updates |
| **6** | iPhone: install Xcode, iOS host app, `BGAppRefreshTask`, notifications. Distribute via TestFlight (needs the Apple Developer Program, $99/yr) | **Opus 5.5 (high)** for the setup, Sonnet for polish | The KMP/iOS toolchain and background APIs are fiddly | It runs on an iPhone |
| ongoing | A chain stops working | **Opus 5.5 (high)** to diagnose; Sonnet if the fix is obvious | | |

**The app itself uses no AI model.** Without a server there's no safe place for an API key, and an APK given to friends can't carry one. If a server is added later, Claude Haiku 5.5 through the Batches API could match products across chains for well under $1 per full catalogue pass.

**How to switch:** at the start of each phase, pick the model in the app's model menu (or `/model` in the CLI). Start a new session and say "Do Phase N of PLAN.md".

## 9. Status after Phase 0

**Built:**
- KMP project (`shared` + `androidApp`). The iOS targets are declared but not compiled, because Xcode isn't installed.
- Model: Bundesland, chains with presence per Bundesland, prices in cents, a pack-size parser and unit prices.
- Adapters for Billa (with `storeId`), Spar, Lidl, Hofer, Penny, MPreis and dm, with a polite HTTP client (17.12.2026: every chain that still exists).
- Room database with append-only price history, and the repository.
- Price-change detection and the bundled German notification.
- 07:15 / first-open refresh policy and the basket refresher.
- Android: exact alarm → expedited WorkManager job → notification, plus rescheduling after reboot, updates and time changes.
- Barcode scan → Open Food Facts → cross-chain comparison.
- Price history: change vs. last week / month / year and the lowest price, per item and for the whole basket, plus "Tiefstpreis seit …" in notifications.
- Older history from the Heisse Preise archive (§6): on-phone, Wi-Fi-only import with matching for every chain (id, barcode, or name + size), gaps marked, DB version 2. Tested against the real archive (277,133 items, 2.1 s on the Mac). Not yet run on a phone.
- Compose screens Suche (with scan), Korb and Einstellungen.
- 17.12.2026: search keeps only hits with every search word (similar hits when there's none; one broader retry for 3+ words); collapsible chain sections; same-product comparison across chains (barcode, or same brand + every product word; unsure matches marked); multi-buy deals as a per-item price; cheapest chain for the whole basket. Matching store brands to each other (Ja! Natürlich vs. Natur*pur vs. dmBio) is not done: it needs a curated mapping and is easy to get wrong.

**Checked on 15 Dec 2026, on this Mac:**
- `./gradlew :shared:testAndroidHostTest`: **44 tests in 10 suites, all pass.** They cover money, pack sizes, Bundesland, the refresh policy (including a DST day), change detection, the notification text, the Billa/Spar/Lidl parsers (Billa against live JSON), scan matching, and item and basket price history.
- `./gradlew :androidApp:lintDebug`: no errors. One warning remains: targetSdk is 36 while API 37 is out. Raise it once the app has run on a phone.
- `./gradlew :androidApp:assembleDebug`: builds `androidApp/build/outputs/apk/debug/androidApp-debug.apk` (22 MB, label "Körb", minSdk 26). It asks for no camera or location permission.
- Build fixes along the way:
  - compileSdk is **37.2**, because Compose Material 3 1.5 requires it. targetSdk stays 36.
  - `fragment-ktx` is pinned, because Play services pulls in fragment 1.0.0.
  - A guard was added for the foreground-service type below API 29.

**Checked on 17 Dec 2026:** 71 tests pass, including one live-fixture test per chain; lint 0 errors; the APK builds. One live search per chain through the app's HTTP client works.

**Live endpoint test (15.12.2026):** see §3.
- **Billa works.** Its real JSON is now the test fixture.
  - The fixture showed that weighed items (e.g. cheese by the kilo) are priced per kg; the parser now handles this.
  - `lowestPrice` turned out to be the 30-day lowest price, not a struck-through price.
- **Spar was broken** (channel removed). Fixed on 17.12.2026 with the new search API (§3).
- **dm works** and has GTINs.
- **Hofer's website blocks** non-browser requests (Akamai 403). Its product API answers plain HTTP (found 17.12.2026, §3).
- Penny 404; MPreis key rejected; old Lidl address 404 (expected). All three have new addresses since 17.12.2026 (§3).

**Not verified:**
- lidl.at and penny.at list only (mostly) weekly offers, so their regular range can't be searched.
- Billa's promotion fields come from the Penny capture (same REWE API); no Billa promotion has been captured yet. dm's promotion fields are unknown.
- The Billa store list and store IDs are unknown. MPreis uses one reference store (8450).
- MPreis items sold by weight weren't in the capture.
- On a phone, scanning a real barcode, tapping the notification and a big basket are untested (22.12.2026).

**Decided 15.12.2026:** every chain that still exists stays. Hofer may be fetched through a hidden WebView (not needed: its API answers plain HTTP). Chains that no longer exist (Unimarkt) are not listed.

**Open questions for you** (none block Phase 1):
- Which Billa store should be the default per Bundesland, and do you want to pick your own store in onboarding?
