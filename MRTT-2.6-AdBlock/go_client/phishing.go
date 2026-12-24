package main

// Сайты-подделки: имя похоже на известный сайт, но это не он. Проверяется
// только имя из DNS-запроса, прямо на телефоне: никуда ничего не отправляется.
// По умолчанию — предупреждение, доступ закрывает только сам пользователь.

import (
	"fmt"
	"log"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"golang.org/x/net/idna"
)

type phishBrand struct {
	name    string
	domains []string // настоящие сайты, первый показывается в предупреждении
	words   []string // имена, которые подделывают
}

var phishBrands = []phishBrand{
	{"Сбербанк", []string{"sberbank.ru", "sberbank.com", "sber.ru", "sberbank.kz", "sberdevices.ru", "sberbank-ast.ru", "sberbankins.ru", "sberbank.by", "sberbank.rs", "sberbank.ba", "sberbank.online", "sberbank-service.ru", "sberbank-school.ru", "sberbank-talents.ru", "sber-bank.by"}, []string{"sberbank"}},
	{"Т-Банк", []string{"tbank.ru", "tinkoff.ru", "tbank-online.com", "tinkoff.com", "tinkoffinsurance.ru", "tinkoffgroup.ru", "tinkoffjournal.ru"}, []string{"tinkoff", "tbank"}},
	{"ВТБ", []string{"vtb.ru", "vtb.com", "vtbbank.com"}, []string{"vtbbank"}},
	{"Альфа-Банк", []string{"alfabank.ru", "alfabank.com", "alfabank.by", "alfabank.ua", "alfa-bank.ru", "alfa-bank.net"}, []string{"alfabank"}},
	{"Газпромбанк", []string{"gazprombank.ru", "gpb.ru", "gazprombank.com", "gazprombank.investments", "gazprombank.tech"}, []string{"gazprombank"}},
	{"Райффайзен", []string{"raiffeisen.ru", "raiffeisen.com", "raiffeisen.at", "raiffeisen.ch", "raiffeisen.hu", "raiffeisen.ro", "raiffeisenonline.ro", "raiffeisen.ua", "raiffeisen.al", "raiffeisen.it", "raiffeisenbank.rs", "raiffeisen-kosovo.com", "raiffeisenbank.ba"}, []string{"raiffeisen"}},
	{"Совкомбанк", []string{"sovcombank.ru"}, []string{"sovcombank"}},
	{"Госуслуги", []string{"gosuslugi.ru", "gosuslugi.kz", "gosuslugi41.ru"}, []string{"gosuslugi", "gosuslugl"}},
	{"Ozon", []string{"ozon.ru", "ozon.com", "ozon.kz", "ozon.by", "ozone.ru", "ozonusercontent.com", "ozon-dostavka.ru", "ozonru.me", "ozon-st.cn", "ozonbank.ru", "ozon.tech", "ozon.travel"}, []string{"ozon"}},
	{"Wildberries", []string{"wildberries.ru", "wb.ru", "wildberries.by", "wildberries.kz", "wildberries.am", "wildberries.ua", "wildberries.kg", "wildberries.uz", "wildberries.ge", "wildberries.eu", "wildberries.net", "wildberries.com"}, []string{"wildberries"}},
	{"Яндекс", []string{"yandex.ru", "ya.ru", "yandex.com", "yandex.net", "yandex.kz", "yandex.by", "yandex.uz", "yandex.com.tr", "yandex.cloud", "yandex.az", "yandex.com.am", "yandex.com.ge", "yandex.co.il", "yandex.kg", "yandex.lt", "yandex.lv", "yandex.md", "yandex.tj", "yandex.tm", "yandex.ee", "yandex.eu", "yandex.fr", "yandex.de", "yandex.aero", "yandex.team", "yandex.st", "yandex.jobs", "yandex.work", "yandex-team.ru", "yandexcloud.net", "yandexadexchange.net", "yandex-bank.net"}, []string{"yandex"}},
	{"Авито", []string{"avito.ru", "avito.st", "avito.ma", "avito.tech", "avito.com"}, []string{"avito"}},
	{"ВКонтакте", []string{"vk.com", "vk.ru", "vkontakte.ru", "vkvideo.ru", "vkontakte.com", "vkuser.net"}, []string{"vkontakte"}},
	{"Одноклассники", []string{"ok.ru", "odnoklassniki.ru"}, []string{"odnoklassniki"}},
	{"Telegram", []string{"telegram.org", "t.me", "telegram.me", "telegram.dog", "telegram-cdn.org", "telegram.im"}, []string{"telegram"}},
	{"WhatsApp", []string{"whatsapp.com", "whatsapp.net", "wa.me", "whatsappbrand.com"}, []string{"whatsapp"}},
	{"СДЭК", []string{"cdek.ru", "cdek.kz", "cdek.by", "cdek.shopping", "cdekforward.com", "cdek.com.tr", "cdek.am", "cdek.market", "cdek-express.com"}, []string{"cdek"}},
	{"Google", []string{"google.com", "google.ru", "google.nl", "googleapis.com", "gmail.com", "google.dev", "google.cn"}, []string{"google"}},
	{"Apple", []string{"apple.com", "icloud.com", "icloud.com.cn", "apple.news", "apple.com.cn", "apple-cloudkit.com", "icloud-content.com"}, []string{"icloud", "appleid"}},
	{"Microsoft", []string{"microsoft.com", "microsoftonline.com", "live.com", "office.com", "outlook.com", "microsoft.net", "microsoftonline.us", "microsoft-falcon.io"}, []string{"microsoft"}},
	{"PayPal", []string{"paypal.com", "paypal.me", "paypalobjects.com", "paypal-prepaid.com", "paypal-community.com", "paypal-corp.com", "paypal-knowledge.com"}, []string{"paypal"}},
	{"Steam", []string{"steamcommunity.com", "steampowered.com", "steamstatic.com", "steamusercontent.com", "steamcontent.com"}, []string{"steamcommunity", "steampowered"}},
	{"Instagram", []string{"instagram.com", "cdninstagram.com", "instagram-brand.com"}, []string{"instagram"}},
	{"Facebook", []string{"facebook.com", "facebook.net", "fbcdn.net", "facebookmail.com"}, []string{"facebook"}},
	{"Binance", []string{"binance.com", "binance.us", "binance.org", "binance.info", "binance.cloud", "binance.vision", "binance.th", "binance.tr", "binance.com.tr", "binance.kz", "binance.je", "binance.sg", "binancefuture.com"}, []string{"binance"}},
	{"Amazon", []string{"amazon.com", "amazon.nl", "amazon.de", "amazonaws.com", "amazon.dev", "amazon.work", "amazon.jobs", "amazon.com.be", "amazon.science"}, []string{"amazon"}},
	{"Rabobank", []string{"rabobank.nl", "rabobank.com", "rabobank.be", "rabobank.com.au"}, []string{"rabobank"}},
	{"ABN AMRO", []string{"abnamro.nl", "abnamro.com"}, []string{"abnamro"}},
	{"DigiD", []string{"digid.nl"}, []string{"digid"}},
	{"PostNL", []string{"postnl.nl", "postnl.com", "postnl.post"}, []string{"postnl"}},
}

// phishLures — слова, которыми подделки дополняют настоящее имя.
var phishLures = map[string]bool{}

// phishCheapZones — зоны, где обычно живут подделки, а сами компании — нет.
var phishCheapZones = map[string]bool{}

// phishHosts — чужие площадки, где настоящее имя сайта стоит в начале законно.
var phishHosts = []string{
	"edgekey.net", "edgesuite.net", "akadns.net", "akamaiedge.net", "akamai.net", "akamaized.net", "cloudflare.net",
	"cdn.cloudflare.net", "fastly.net", "cloudfront.net", "trafficmanager.net", "azureedge.net", "azurefd.net",
	"amazonaws.com", "gcdn.co", "cdnvideo.ru", "translate.goog", "ampproject.org", "archive.org", "googleusercontent.com",
	"spf.protection.outlook.com", "nrdp.net", "lencr.org", "in-addr.arpa", "arpa", "wbx2.com", "uptodown.com", "aptoide.com", "softonic.com", "malavida.com",
}

// phishWords — обычные слова, похожие на известные имена.
var phishWords = map[string]bool{"telegraf": true, "telegra": true, "telegraph": true, "goggle": true, "oberbank": true, "pcloud": true, "gcloud": true, "scloud": true, "4cloud": true, "ihcloud": true, "whatwapp": true}

func init() {
	for _, w := range strings.Fields("login log vhod voiti signin sign auth account accounts secure security verify verification confirm " +
		"support pay payment oplata oplatit bonus bonusy podarok podarki prize priz gift akcia akciya promo vyplata vyplaty " +
		"lk kabinet lichnyi online onlain id help wallet update unlock restore refund vozvrat dostavka delivery claim " +
		"free premium nitro vip cashback kompensaciya compensation zayavka anketa golosovanie vote") {
		phishLures[w] = true
	}
	for _, z := range strings.Fields("xyz top site online click shop icu live fun pro lol cfd sbs buzz monster space store website link " +
		"info club vip win bid loan work rest cam mom cyou tk ml ga cf gq pw su biz ws quest beauty hair skin help cc life world today") {
		phishCheapZones[z] = true
	}
}

// phishSkeleton сводит похожие символы к одному виду: русская «а» и латинская
// «a» выглядят одинаково, как и «0» с «o».
var phishSkeleton = strings.NewReplacer(
	"а", "a", "в", "b", "с", "c", "е", "e", "ё", "e", "к", "k", "м", "m", "н", "h", "о", "o", "р", "p", "т", "t", "у", "y", "х", "x",
	"і", "i", "ј", "j", "ѕ", "s", "ԁ", "d", "ɡ", "g", "ӏ", "l", "ı", "i",
	"0", "o", "1", "l", "3", "e", "4", "a", "6", "b", "8", "b", "5", "s", "@", "a", "vv", "w", "rn", "m",
	"à", "a", "á", "a", "â", "a", "ä", "a", "å", "a", "ç", "c", "è", "e", "é", "e", "ê", "e", "ë", "e", "ì", "i", "í", "i",
	"î", "i", "ï", "i", "ñ", "n", "ò", "o", "ó", "o", "ô", "o", "ö", "o", "ù", "u", "ú", "u", "û", "u", "ü", "u", "ý", "y",
)

type phishHit struct {
	brand string
	real  string
	why   string
}

func isRealBrandHost(host string) bool {
	for i := range phishBrands {
		for _, d := range phishBrands[i].domains {
			if host == d || strings.HasSuffix(host, "."+d) {
				return true
			}
		}
	}
	return false
}

// checkPhishing решает по имени, похож ли сайт на подделку.
func checkPhishing(host string) (phishHit, bool) {
	host = normHost(host)
	if len(host) > 253 || !strings.Contains(host, ".") || isRealBrandHost(host) || domainIn(phishHosts, host) {
		return phishHit{}, false
	}
	site := siteKey(host)
	label, zone, _ := strings.Cut(site, ".")
	if i := strings.LastIndexByte(zone, '.'); i >= 0 {
		zone = zone[i+1:]
	}
	plain := label
	if strings.HasPrefix(label, "xn--") {
		if u, err := idna.ToUnicode(label); err == nil {
			plain = strings.ToLower(u)
		}
	}
	if phishWords[plain] {
		return phishHit{}, false
	}
	shape := phishSkeleton.Replace(plain)
	for i := range phishBrands {
		b := &phishBrands[i]
		regional := false // google.com.br: сайт самой компании в другой стране
		for _, w := range b.words {
			regional = regional || plain == w && !phishCheapZones[zone]
			if why := phishWord(plain, shape, zone, w); why != "" {
				return phishHit{b.name, b.domains[0], why}, true
			}
		}
		if regional {
			return phishHit{}, false
		}
		// Настоящий адрес в начале чужого: sberbank.ru.vhod-lk.com.
		for _, d := range b.domains {
			if rest, ok := strings.CutPrefix(strings.TrimPrefix(host, "www."), d); ok && (rest[0] == '.' || rest[0] == '-') {
				return phishHit{b.name, b.domains[0], "настоящий адрес вставлен в чужой"}, true
			}
		}
	}
	return phishHit{}, false
}

func phishWord(plain, shape, zone, word string) string {
	// Короткие имена случайно похожи на многие слова: для них — только замена
	// символов и явная приманка.
	if shape == phishSkeleton.Replace(word) && plain != word {
		return "похожие символы вместо букв"
	}
	if plain == word {
		if phishCheapZones[zone] && len(word) >= 6 {
			return "чужая зона ." + zone
		}
		return ""
	}
	if tokens := strings.Split(shape, "-"); len(tokens) > 1 {
		has, lure := false, false
		for _, t := range tokens {
			has = has || t == word
			lure = lure || phishLures[t]
		}
		if has && lure {
			return "лишнее слово в имени"
		}
	} else if len(word) >= 6 {
		if rest, ok := strings.CutPrefix(shape, word); ok && len(rest) >= 3 && phishLures[rest] {
			return "лишнее слово в имени"
		}
		if rest, ok := strings.CutSuffix(shape, word); ok && len(rest) >= 3 && phishLures[rest] {
			return "лишнее слово в имени"
		}
	}
	if len(word) >= 8 && oneTypo(shape, word) {
		return "отличается одной буквой"
	}
	if len(word) >= 6 && oneTypo(shape, word) && phishCheapZones[zone] {
		return "отличается одной буквой"
	}
	return ""
}

// oneTypo — одна замена, вставка, пропуск или перестановка соседних букв.
func oneTypo(a, b string) bool {
	if a == b || len(a)-len(b) > 1 || len(b)-len(a) > 1 {
		return false
	}
	i := 0
	for i < len(a) && i < len(b) && a[i] == b[i] {
		i++
	}
	ra, rb := a[i:], b[i:]
	switch {
	case len(ra) == len(rb)+1:
		return ra[1:] == rb
	case len(rb) == len(ra)+1:
		return rb[1:] == ra
	}
	if ra[1:] == rb[1:] {
		return true
	}
	return len(ra) >= 2 && ra[0] == rb[1] && ra[1] == rb[0] && ra[2:] == rb[2:]
}

// phishGuard помнит решения пользователя и не повторяет предупреждения.
type phishGuard struct {
	enabled atomic.Bool
	mu      sync.Mutex
	allowed map[string]bool
	blocked map[string]bool
	warned  map[string]time.Time
	emit    func(string)
}

var phishing = newPhishGuard()

func newPhishGuard() *phishGuard {
	return &phishGuard{allowed: map[string]bool{}, blocked: map[string]bool{}, warned: map[string]time.Time{},
		emit: func(line string) { fmt.Println(line) }}
}

// command: ON, OFF, ALLOW|сайт, BLOCK|сайт.
func (g *phishGuard) command(line string) {
	action, host, _ := strings.Cut(line, "|")
	switch action {
	case "ON":
		g.enabled.Store(true)
		return
	case "OFF":
		g.enabled.Store(false)
		return
	}
	if host == "" {
		return
	}
	site := siteKey(host)
	g.mu.Lock()
	defer g.mu.Unlock()
	switch action {
	case "ALLOW":
		g.allowed[site] = true
		delete(g.blocked, site)
	case "BLOCK":
		g.blocked[site] = true
		delete(g.allowed, site)
	}
}

// check вызывается на каждый DNS-запрос. true — пользователь закрыл сайт.
func (g *phishGuard) check(host string) bool {
	if !g.enabled.Load() || host == "" {
		return false
	}
	site := siteKey(host)
	g.mu.Lock()
	if g.blocked[site] {
		g.mu.Unlock()
		return true
	}
	if g.allowed[site] || time.Since(g.warned[site]) < 30*time.Minute {
		g.mu.Unlock()
		return false
	}
	g.mu.Unlock()
	hit, ok := checkPhishing(host)
	if !ok {
		return false
	}
	g.mu.Lock()
	if len(g.warned) > 512 {
		clear(g.warned)
	}
	first := time.Since(g.warned[site]) >= 30*time.Minute
	g.warned[site] = time.Now()
	g.mu.Unlock()
	if first {
		log.Printf("[ЗАЩИТА] %s похож на подделку: %s (%s), настоящий %s", site, hit.brand, hit.why, hit.real)
		g.emit("MRTT_PHISH|" + site + "|" + hit.brand + "|" + hit.real + "|" + hit.why)
	}
	return false
}
