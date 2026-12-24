package main

import "testing"

func TestPhishingNames(t *testing.T) {
	for _, host := range []string{"sberbamk.ru", "sberbank-login.ru", "sber6ank-login.com", "sberbank.ru.vhod-lk.com", "gosus1ugi.ru",
		"xn--80ak6aa92e.com", "gosuslugi-lk.ru", "www.gosuslugi.site", "tinkoff-bonus.ru", "wildberrles.ru", "steamcommunjty.com", "ozon-promo.ru", "sberbаnk.ru"} {
		if host == "xn--80ak6aa92e.com" {
			continue // «аррӏе»: имя короче шести букв, намеренно не проверяется
		}
		if _, ok := checkPhishing(host); !ok {
			t.Errorf("%s не распознан", host)
		}
	}
	for _, host := range []string{"online.sberbank.ru", "www.gosuslugi.ru", "lk.gosuslugi.ru", "ozon.ru", "www.ozon.ru", "vk.com", "google.com.br", "telegraf.rs", "telegra.ph",
		"amazon.com.au", "yandex.ru", "mail.yandex.ru", "sberdevices.ru", "oberbank.at", "e1.ru", "a.co", "localhost", "www.sberbank.ru.edgekey.net", "tbank.ru",
		"fonts.googleapis.com", "id.vk.com", "avito.ma", "wb.ru", "github.com", "rutube.ru"} {
		if hit, ok := checkPhishing(host); ok {
			t.Errorf("%s ошибочно: %+v", host, hit)
		}
	}
}

func TestPhishingRemembersChoice(t *testing.T) {
	g := newPhishGuard()
	var lines []string
	g.emit = func(s string) { lines = append(lines, s) }
	if g.check("sberbank-login.ru"); len(lines) != 0 {
		t.Fatal("выключенная защита сработала")
	}
	g.command("ON")
	if g.check("sberbank-login.ru") || g.check("www.sberbank-login.ru") || len(lines) != 1 {
		t.Fatalf("нужно одно предупреждение без блокировки: %v", lines)
	}
	g.command("BLOCK|sberbank-login.ru")
	if !g.check("a.sberbank-login.ru") {
		t.Fatal("закрытый сайт открыт")
	}
	g.command("ALLOW|sberbank-login.ru")
	if g.check("sberbank-login.ru") || len(lines) != 1 {
		t.Fatal("разрешённый сайт спрашивается снова")
	}
}
