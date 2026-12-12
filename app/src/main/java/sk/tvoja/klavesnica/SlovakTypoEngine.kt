package sk.tvoja.klavesnica

import android.content.Context
import kotlin.math.abs
import kotlin.math.min

/**
 * Offline slovenský slovník + QWERTZ-vážený opravovač preklepov + učenie vlastných slov používateľa.
 * Funguje okamžite na každom telefóne bez ohľadu na systémový SpellChecker.
 */
class SlovakTypoEngine(context: Context) {

    private val prefs = context.getSharedPreferences("sk_user_dict", Context.MODE_PRIVATE)
    private val suppressedPrefs = context.getSharedPreferences("sk_suppressed_words", Context.MODE_PRIVATE)
    private val baseWords: Set<String>
    private val wordsByLength: Map<Int, List<String>>
    private val userWords = mutableMapOf<String, Int>()
    private val suppressedWords = mutableSetOf<String>()

    // Súradnice klávesov na našej QWERTZ klávesnici (x: 0..9, y: 0..2) pre výpočet blízkosti preklepu
    private val keyCoords = mapOf(
        'q' to (0.0f to 0.0f), 'w' to (1.0f to 0.0f), 'e' to (2.0f to 0.0f), 'é' to (2.0f to 0.0f),
        'r' to (3.0f to 0.0f), 'ŕ' to (3.0f to 0.0f), 't' to (4.0f to 0.0f), 'ť' to (4.0f to 0.0f),
        'z' to (5.0f to 0.0f), 'ž' to (5.0f to 0.0f), 'u' to (6.0f to 0.0f), 'ú' to (6.0f to 0.0f),
        'i' to (7.0f to 0.0f), 'í' to (7.0f to 0.0f), 'o' to (8.0f to 0.0f), 'ó' to (8.0f to 0.0f), 'ô' to (8.0f to 0.0f),
        'p' to (9.0f to 0.0f),

        'a' to (0.2f to 1.0f), 'á' to (0.2f to 1.0f), 'ä' to (0.2f to 1.0f),
        's' to (1.2f to 1.0f), 'š' to (1.2f to 1.0f), 'd' to (2.2f to 1.0f), 'ď' to (2.2f to 1.0f),
        'f' to (3.2f to 1.0f), 'g' to (4.2f to 1.0f), 'h' to (5.2f to 1.0f),
        'j' to (6.2f to 1.0f), 'k' to (7.2f to 1.0f), 'l' to (8.2f to 1.0f), 'ľ' to (8.2f to 1.0f), 'ĺ' to (8.2f to 1.0f),

        'y' to (1.2f to 2.0f), 'ý' to (1.2f to 2.0f), 'x' to (2.2f to 2.0f),
        'c' to (3.2f to 2.0f), 'č' to (3.2f to 2.0f), 'v' to (4.2f to 2.0f),
        'b' to (5.2f to 2.0f), 'n' to (6.2f to 2.0f), 'ň' to (6.2f to 2.0f), 'm' to (7.2f to 2.0f)
    )

    init {
        val set = HashSet<String>(2500)
        set.addAll("aby ahoj aj ak ako akoby akosi aktualizácia aktualizáciu aká aké akí aký ale alebo alebož ani apríl asi august auto autom až baba babička babka baviť bazén bez bežať bežne biely blbosť blog blok blízko bod bodka bodku boh bohatý boj bojať bol bola bolesť boli bolieť bolo bude budem budeme budete budeš budova budovať budú budúcnosti byt báť bývať celkom celý cena cenník cesta ceste cestovať chce chcem chceme chcete chceš chcieť chcú chladný chlap chlapec chlieb chodba chodiť chuť chvíľa chyba chytiť chýbať cieľ citlivosť cudzí cukor cvičenie cítiť darček dať dcéra december deň diakritika diakritiku displej dnes dnešný dnu do dobehnúť dobre dobrý dochádzať dodať dohoda dohodnúť dok dokola dokonca doktor dokument dokázať dole dom doma domov domáci dopad dopredu dostať dostávať dosť doteraz dotknúť dotyk dovolenka dovoliť dozvedieť drahý druh druhý dráha držať duch duša dvere dátum dávať dávno dôležitý dýchať dĺžeň email energia espresso euro európa existovať ešte fajn fakt farba február film firma fitko fotiť fotka fotku fotky fotoaparát fungovať funguje funkcia fúkať garáž gesto guma hala hlad hladný hlas hlava hlavne hlavný hlboký hlúposť hnev hnevať hneď hodina hodiny hodiť hodnota hora hore horný horúci horšie horší hosť hotel hotový hovoriť hra hranica hrať hrniec hrozný hrubý hudba hádať hádzať hľadať iba ich idea ideálny ihneď ikona inak informácia internet iný inštalovať inštalácia isto istý ja jablko jabĺčko jadrový jak jama január jar jasné jasný jazyk jeden jediný jedlo jedna jedni jedno jednoduchý jednou jeho jej jemný jeseň jesť ježko juh juzný júl jún kabát kam kamarát kamarátka kameň kancelária kapusta karta kategória kaviareň každý kde keby kedy kedykoľvek kečup keď kilo kláves klávesnica klávesnice klávesnici klávesnicu klávesy kniha knižnica koberec koleno koleso konečne koniec kontrola kontrolovať končiť kopať kopírovať koruna kostol koľko košeľa krabica kraj krajina krava kreslo krk krok kromě kruh krv kryt krása krásny krátky ktorá ktoré ktorí ktorý ku kuchyňa kupovať kurz kus kvet kyber káva kávu kávy kópia kôň kôš kúpať kúpiť kúskom kľud kľudne kľúč lebo lekár lekáreň len lepšie lepší letieť leto ležať list logika lokálny lopta loviť loď láska láskavý lístok líška majú malý mama mamička manžel manželka mapa marec maslo materinský mať med medzera medzerník medzeru medzi menej meniť meno menšie merať mesiac miestnosť miesto milovať milý minulosť minulý minúta misa mladý mlieko mnoho mobil mobile mobilný moc moja moje moji more mosadz most motor možno možnosť mrak mráz muž my myslia myslí myslím myslíme myslíte myslíš myš myšlienka má máj málo mám máme máte máš mäkčeň mäso môcť môj môže môžem môžeme môžete môžeš môžu múdry mŕtvy na nad nahor nahradiť nahrať najlepšie najlepší najmenej najviac nakúpiť namiesto naposledy napraviť napriek napríklad napísať napíše napíšem napíšeš narodeniny naspäť nastavenia nastaveniach nastavenie nastaviť naučiť navrhnúť nazdar nazvať naša naše naši našťastie nebe nebo nech nechať nechcem nedeľa nedá nedávno nefunguje nejak nejaká nejaké nejaký nemôžem neskôr nevadí nevidím neviem nie niekde niekedy niekto niečo nikam nikde nikdy nikto nič nižšie no noc noha normálne normálny nos nosiť november novinky nový nuda nudiť nádhera nádherný nájsť nákup nálada nápad návrh náš nízky nútiť oba obaja obchod obed objaviť oblasť obliecť obloha obraz obrazovka obrázok obsah obsiahnuť obyčajný občas od oddych oddýchnuť odkaz odkiaľ odpoludnie odpovedať odpoveď odpusť odrážať odísť oheň ohľad okamžite okno oko okolo okraj október omnoho on ona oni ono ony oprava opravené opraviť opravné opravný oprieť opäť opýtať organizovať originál osmička osoba osobne ostatný ostrov otec otvorený otvoriť otázka otáznik oveľa ovocie ozaj ozvať očakávať oči padať padnúť pani papier para park parkovať partia paráda pas pekne pekný peniaze pero pes pesnička piatok pieseň pivo platiť plný plocha plán plánovať po pochopiť pod podariť podať podobný podpis podpora podporovať podpísať pohoda pohyb pohybovať pohár pohľad pojať pokiaľ pokoj pokračovať pokus pokúsiť pol pole polievka poloha polovica položiť pomaly pomalý pomoc pomáhať pomôcť pondelok ponuka ponúknuť popoludní poprosiť poriadne poriadok porovnať posielať poslať posledný posteľ postup postupne posunúť potiahnuť potom potreba potrebovať potrebuje potrebujem potrebujeme potrebujete potrebuješ použiť používať povedať poveriť povolenie povoliť povrch pozajtra pozdrav pozdraviť pozerať poznať poznámka pozor pozrieť pozvať pozícia počas počkať počuť počítač počúvať prach pracovať pracovný pravda pravidlo pravopis pravý pre prebehla prebehlo prebehol prechádzať prechádzka pred predať predsa predstava predstaviť predtým predvčerom predávať prejsť preklad preklep preklepov preklepy prekvapenie prekvapiť premeniť premýšľať prepnúť prepáč prepáčiť prepínač presne presnejšie presný prestať prestávka presunúť preto prečo prečítať prežiť pri priateľ priateľka pridať pridávať prijať prijímať priniesť pritom priznať problém program programovať projekt prosiť proste prostriedok prosím proti prst prsty prvok prvý práca práci prádlo práve prázdny príbeh príchod príjemný príklad príliš prípad prípadne príroda prístup prísť pršať psa psík pán páni päta pätka päť písať písmeno písmená píše píšem píšeme píšete píšeš píšu pýtať rada radi radosť radšej rana raňajky riešenie riešiť robia robí robím robíme robíte robíš rovnako rovnaký rovný rozbiť rozdiel rozhodnutie rozhodnúť rozhovor rozprávať rozum rozumieť ruka ruky rušiť ružový ryba rád ráno rýchlejšie rýchlo rýchly sa sama sami samo samozrejme schovať schránka screenshot sedem sedieť sekunda sem seno september septembri server sestra set sieť sila silno silný situácia skutočne skutočný skvelé skvelý skúsenosť skúsiť skúša skúšajú skúšam skúšame skúšate skúšaš skúšať slabý sladký sledovať slečna slnko slovenský slovenčina slovník slovo slová slávny slúžiť smer smerovať smiať smiech smola smrť sneh snežiť sobota soľ spať spievať spojiť spokojný spoločnosť spoločný spomenúť spomienka spraviť spravím správa správať správne správny správu správy spánok späť spýtať srdce st starosti starý stavať stavba stačiť stena stihnúť stopa stovka strach strana stratiť stred streda stretnutie stretnúť strom stál stále stáť stôl suchý sukňa super sused susedný svet svetlo sviatok svietiť svoj svoja svoje svoji syn systém sám súbor súhlas súhlasiť súkromný súčasť tak takisto takmer takto taká také taký tam tamten teda tehla telefón telefóne televízia telo tema ten tento teplo teplý teraz teta text tešiť ticho tichý tie tieto tiež tisíc tlačidlo tlačidlá to topánky toto tovar točiť toľko treba tri trocha trochu trošku trvať trápiť tráva tréning tu tvoj tvoja tvoje tvoji tvoriť tvrdý tvár tá táto téma títo tú tým týždeň ucho udalosť udať udržať ujsť ukazovať ukázať ulica uložiť umývať unavený univerzita urobiť urobím určite určiť utekať utorok učiteľ učiť už užívať vankúš variť vaša vaše vaši vec veci vedia vedieť vedľa vek veriť veselý veta večer večera veľa veľký veľmi viac vidia vidieť vidí vidím vidíme vidíte vidíš vie viem vieme viete vietor vieš vkladať vlak vlas vlastne vlastný vlasy vnútri voda vodič vodu vojna vokáň von vonku voziť vpravo vravieť vrch vrátiť vstup vtedy vy vybrať vydať vydržať vyhrať vyhľadať vymazať vymenovať vypnúť vypísať vyriešiť vyskúšať vysoko vysoký vysvetliť vytvoriť využiť vziať vzťah váha váš vážiť väčšie väčšina väčší víkend víno vísť vôbec vôňa výborne výborný východ výkon výkričník výzva včera vďaka vďačný vľavo všetci všetko všetky vždy za zachrániť zadný zajtra zamestnanie zaplatiť zapnúť zapísať zastaviť zatiaľ zaujímavý zavolať zavrieť začať začiatok začínať zbierať zbytočne zdravie zdravý zdvihnúť zelený zem zima zimný zistiť zisťovať zlato zle zložiť zlý zmena zmeniť zmysel znamenať znova znovu známy zobraziť zobrať zostať zostávať zoznam zrkadlo zub zuby zvuk zvyšok záhrada základ základný zákon záležitosť západ zápas záujem zážitok zísť áno ísť údaj úroveň úspech úspešný ústa úžasný čaj čakať čapica čas často časť čau čerstvý čert čerta červený čiarka čiarku čierny čistý čiže čo čokoľvek čoskoro čudný čudovať číslo čítať ďakovať ďakujem ďalej ďalší ľahko ľahký ľahnúť ľudia ľudský ľutovať šanca šesť široký šiť škoda škola školenie šofér šoférovať šport štvorček štvrtok štyri šum šéf šťastie šťastný ťažko ťažký že žena žiak žiaľ život žiť žltý".split(" "))
        baseWords = set
        wordsByLength = set.groupBy { it.length }
        loadUserWords()
    }

    private fun loadUserWords() {
        for ((k, v) in prefs.all) {
            if (v is Int && k.length >= 2) {
                userWords[k] = v
            }
        }
        for ((k, v) in suppressedPrefs.all) {
            if (v == true && k.length >= 2) {
                suppressedWords.add(k)
            }
        }
    }

    fun learnWord(rawWord: String) {
        val w = rawWord.trim().lowercase()
        if (w.length < 3 || !w.all { it.isLetter() }) return
        if (suppressedWords.remove(w)) {
            suppressedPrefs.edit().remove(w).apply()
        }
        val count = (userWords[w] ?: 0) + 1
        userWords[w] = count
        prefs.edit().putInt(w, count).apply()
    }

    fun removeWord(rawWord: String) {
        val w = rawWord.trim().lowercase()
        if (w.isEmpty()) return
        userWords.remove(w)
        prefs.edit().remove(w).apply()
        if (baseWords.contains(w)) {
            suppressedWords.add(w)
            suppressedPrefs.edit().putBoolean(w, true).apply()
        }
    }

    fun isKnownWord(rawWord: String): Boolean {
        val w = rawWord.lowercase()
        if (suppressedWords.contains(w)) return false
        return baseWords.contains(w) || (userWords[w] ?: 0) >= 1
    }

    fun getSuggestions(rawInput: String, maxResults: Int = 3): List<String> {
        val input = rawInput.trim().lowercase()
        if (input.length < 2) return emptyList()

        val strippedInput = stripDiacritics(input)
        val candidates = mutableListOf<Pair<String, Float>>()

        // 1. Vlastné naučené slová používateľa
        for ((uWord, freq) in userWords) {
            if (abs(uWord.length - input.length) > 2) continue
            val dist = weightedEditDistance(input, uWord)
            if (dist <= maxAllowedDistance(input.length)) {
                val bonus = min(freq * 0.15f, 0.6f)
                candidates.add(uWord to (dist - bonus))
            }
        }

        // 2. Základný slovenský slovník (rovnaká dĺžka +- 1)
        val minLen = (input.length - 1).coerceAtLeast(2)
        val maxLen = input.length + 1
        for (len in minLen..maxLen) {
            val bucket = wordsByLength[len] ?: continue
            for (word in bucket) {
                if (suppressedWords.contains(word)) continue
                // Rýchly filter: ak sa dĺžka líši alebo prvé písmeno nie je susedné a slovo je krátke
                val dist = weightedEditDistance(input, word)
                if (dist <= maxAllowedDistance(input.length)) {
                    // Bonus za doplnenie diakritiky (napr. "skusam" -> "skúšam")
                    val diacriticBonus = if (stripDiacritics(word) == strippedInput && word != input) -0.45f else 0f
                    candidates.add(word to (dist + diacriticBonus))
                }
            }
        }

        if (candidates.isEmpty()) return emptyList()

        // Zoradiť podľa najmenšej váženej vzdialenosti, odstrániť duplicity a samotný vstup ak nie je jediný
        val sorted = candidates
            .groupBy { it.first }
            .map { (word, list) -> word to list.minOf { it.second } }
            .sortedBy { it.second }

        val result = mutableListOf<String>()
        for ((word, score) in sorted) {
            if (word == input && sorted.size > 1 && score == 0f) {
                // Ak je slovo napísané správne, dáme ho až na 2. miesto alebo vynecháme, ak existujú lepšie varianty s diakritikou
                continue
            }
            result.add(word)
            if (result.size >= maxResults) break
        }
        return result
    }

    private fun maxAllowedDistance(len: Int): Float = when {
        len <= 3 -> 1.1f
        len <= 5 -> 1.6f
        len <= 8 -> 2.2f
        else -> 2.7f
    }

    private fun charSubstitutionCost(a: Char, b: Char): Float {
        if (a == b) return 0f
        if (stripDiacriticChar(a) == stripDiacriticChar(b)) return 0.25f

        val ca = keyCoords[a]
        val cb = keyCoords[b]
        if (ca != null && cb != null) {
            val dx = ca.first - cb.first
            val dy = ca.second - cb.second
            val distSq = dx * dx + dy * dy
            // Susedný kláves na QWERTZ (napr. w<->e, a<->e, s<->d) má cenu len 0.45 namiesto 1.0!
            if (distSq <= 1.55f) return 0.45f
            if (distSq <= 2.6f) return 0.75f
        }
        return 1.05f
    }

    private fun weightedEditDistance(s1: String, s2: String): Float {
        val m = s1.length
        val n = s2.length
        if (abs(m - n) > 2) return 99f

        var prev = FloatArray(n + 1) { it.toFloat() }
        var curr = FloatArray(n + 1)

        for (i in 1..m) {
            curr[0] = i.toFloat()
            var rowMin = curr[0]
            val c1 = s1[i - 1]
            for (j in 1..n) {
                val c2 = s2[j - 1]
                val subCost = prev[j - 1] + charSubstitutionCost(c1, c2)
                val delCost = prev[j] + 0.95f
                val insCost = curr[j - 1] + 0.95f
                var v = min(subCost, min(delCost, insCost))

                // Transpozícia susedných písmen (napr. "tehdy" -> "vtedy" / prehodené dva znaky)
                if (i > 1 && j > 1 && c1 == s2[j - 2] && s1[i - 2] == c2) {
                    v = min(v, prev[j - 2] + 0.5f)
                }
                curr[j] = v
                if (v < rowMin) rowMin = v
            }
            if (rowMin > 3.0f) return 99f
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[n]
    }

    private fun stripDiacriticChar(c: Char): Char = when (c) {
        'á', 'ä' -> 'a'
        'č' -> 'c'
        'ď' -> 'd'
        'é' -> 'e'
        'í' -> 'i'
        'ľ', 'ĺ' -> 'l'
        'ň' -> 'n'
        'ó', 'ô' -> 'o'
        'ŕ' -> 'r'
        'š' -> 's'
        'ť' -> 't'
        'ú' -> 'u'
        'ý' -> 'y'
        'ž' -> 'z'
        else -> c
    }

    private fun stripDiacritics(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) sb.append(stripDiacriticChar(c))
        return sb.toString()
    }
}
