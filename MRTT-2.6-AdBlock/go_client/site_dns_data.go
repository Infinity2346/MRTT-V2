package main

import (
	"strings"

	"golang.org/x/net/publicsuffix"
)

// Российские зоны. Список совпадает с RuDomainLists.kt.
var ruTLDs = map[string]bool{
	"ru": true, "su": true, "xn--p1ai": true, "moscow": true, "xn--80adxhks": true,
	"tatar": true, "xn--d1acj3b": true, "xn--p1acf": true, "yandex": true,
}

// Российские сервисы вне российских зон.
var ruDomains = []string{
	"vk.com", "vk.me", "vk.cc", "userapi.com", "vk-cdn.net", "cdn-vk.net", "vkuser.net",
	"vkuservideo.net", "vkuseraudio.com", "vkuserlive.net", "yastatic.net", "yandex.net",
	"yandex.com", "yandexcloud.net", "mycdn.me", "wbstatic.net", "wbcontent.net",
	"wildberries.by", "ozonusercontent.com", "ozon.com", "avito.st", "emias.info",
	"4pda.to", "sberbank.com", "ru.com",
}

// Сервисы, которые закрывают вход по стране. Для них сначала пробуются DNS,
// подставляющие свой адрес входа: Xbox DNS и Comss.
var geoLimitedDomains = []string{
	"gemini.google.com", "aistudio.google.com", "generativelanguage.googleapis.com",
	"notebooklm.google.com", "alkalimakersuite-pa.clients6.google.com", "bard.google.com",
	"proactivebackend-pa.googleapis.com", "chatgpt.com", "openai.com", "oaistatic.com",
	"oaiusercontent.com", "sora.com", "claude.ai", "anthropic.com", "copilot.microsoft.com",
	"perplexity.ai", "grok.com", "x.ai", "spotify.com", "netflix.com", "tiktok.com",
	"xbox.com", "xboxlive.com", "elevenlabs.io", "canva.com", "notion.so",
	"supercell.com", "brawlstarsgame.com", "clashroyaleapp.com", "clashofclans.com",
}

func domainIn(list []string, host string) bool {
	for _, d := range list {
		if host == d || strings.HasSuffix(host, "."+d) {
			return true
		}
	}
	return false
}

func normHost(host string) string {
	return strings.TrimSuffix(strings.ToLower(strings.TrimSpace(host)), ".")
}

// siteKey — сайт, к которому относится домен: a.b.example.co.uk → example.co.uk.
func siteKey(host string) string {
	host = normHost(host)
	if site, err := publicsuffix.EffectiveTLDPlusOne(host); err == nil {
		return site
	}
	return host
}

func isRussianDomain(host string) bool {
	host = normHost(host)
	if i := strings.LastIndexByte(host, '.'); i >= 0 && ruTLDs[host[i+1:]] {
		return true
	}
	return domainIn(ruDomains, host)
}
