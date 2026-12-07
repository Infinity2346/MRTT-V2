# MDTT

DNS-туннель MRTT для выдачи TURN-доступа, когда VPS напрямую недоступен
(белые списки). Основан на [MasterDnsVPN](https://github.com/masterking32/MasterDnsVPN)
(коммит 7198b45, © 2026 Amin Mahmoudi, лицензия MIT, см. `LICENSE`).

В MRTT сервер MDTT работает в режиме TCP и пересылает каждый поток только на
адрес выдачи TURN своего VPS: через DNS идёт лишь короткий HTTPS-обмен с
закреплённым сертификатом, сам трафик туннеля через DNS не ходит.
