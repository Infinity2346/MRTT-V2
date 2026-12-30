// Вход в WB Chat: сообщает приложению токен, ключ проверки и номер аккаунта,
// которые страница chat.wb.ru и так держит у себя, и находит номер второго
// аккаунта по имени. Работу страницы не меняет.
//
// Сайт WB хранит вход по-разному, поэтому токен ищется во всех местах, где
// страница им пользуется. Найденное ещё не вход: у WB бывают и анонимные токены.
// Сам по себе вход засчитывается, только когда WB принял токен. Если WB этого не
// подтвердил, а человек нажал «Проверить вход», токен отдаётся с пометкой: его
// проверит сервер.
(function () {
    'use strict';
    var home = 'https://chat.wb.ru';
    if (window !== window.top || location.origin !== home || window.__mrttWb) return;

    var tokenPath = '/oauth-bff/api/v1/token';
    var callPath = '/api/vcs/v1/p2p/calls:initiateCall';
    // Так вход проверяет сама страница WB: POST с токеном. Настройки профиля
    // (/api/platform/v2/...) принимают токен другой службы и на живой вход
    // отвечают 401/503 — судить по ним нельзя, из-за них отчёт и врал.
    var infoPath = '/oauth-bff/api/v2/user-info';
    var ownPath = /^\/api\/platform\/v\d+\/users\/([^/]+)\/(privacySettings|contacts)(\/|$)/;
    var jwt = /eyJ[\w-]{8,}\.[\w-]{8,}\.[\w-]{8,}/g;
    var tokenNames = ['accessToken', 'access_token'];
    var keyNames = ['validationKey', 'validation_key'];
    var claimNames = ['sub', 'uid', 'userId', 'user_id', 'wbid', 'wbUserId', 'accountId', 'account_id'];
    var userNames = ['username', 'userName', 'user_name', 'nickname', 'nick', 'login', 'handle', 'shortName', 'link'];
    var idNames = ['userId', 'user_id', 'uid', 'wbid', 'wbUserId', 'accountId', 'account_id', 'peerId', 'contactId', 'id'];
    var scanLimit = 262144;

    var bridge = window.MrttWbAuth, pageFetch = window.fetch;
    var tokens = [], key = '', keys = [], pageUsers = [], session = null, sent = '';
    var asked = 0, asking = false, probing = false, scanned = 0, ticks = 0, control = 0;
    // Страница может запретить соединения целиком (CSP). Тогда наши запросы
    // не уходят вовсе, и без этой пометки видно только «нет ответа».
    try {
        document.addEventListener('securitypolicyviolation', function (event) {
            notes.csp = (event.violatedDirective || '') + ' ' + mask(event.blockedURI || '');
        });
    } catch (_) { /* старый браузер */ }
    var want = '', callee = '', calleeFrom = '';
    var tokenMethod = 'POST', calls = {};
    var requests = {}, sockets = {}, places = {}, notes = {}, answers = {};

    // ---- разбор значений -------------------------------------------------

    function text(value) {
        return typeof value === 'string' && value.length <= 8192 && value && !/[^!-~]/.test(value) ? value : '';
    }

    function number(value) {
        var id = typeof value === 'number' || typeof value === 'bigint' ? String(value) : text(value);
        return /^[A-Za-z0-9_.:-]{1,128}$/.test(id) && id !== '.' && id !== '..' ? id : '';
    }

    function claimsOf(token) {
        try {
            var part = token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/');
            var claims = JSON.parse(atob(part + '==='.slice((part.length + 3) % 4)));
            return claims && typeof claims === 'object' ? claims : {};
        } catch (_) {
            return {};
        }
    }

    // В байтовом сообщении к подписи может прилипнуть соседний байт. Длина подписи
    // известна по её виду, лишнее отрезаем.
    var signatures = { HS256: [43], HS384: [64], HS512: [86], ES256: [86], ES384: [128], EdDSA: [86], RS256: [342, 512, 683], PS256: [342, 512, 683], RS512: [342, 512, 683] };
    function trim(token) {
        try {
            var parts = token.split('.');
            var alg = JSON.parse(atob(parts[0].replace(/-/g, '+').replace(/_/g, '/'))).alg;
            var size = (signatures[alg] || []).filter(function (n) { return n < parts[2].length && parts[2].length - n < 40; }).pop();
            if (size && signatures[alg].indexOf(parts[2].length) < 0) return parts[0] + '.' + parts[1] + '.' + parts[2].slice(0, size);
        } catch (_) { /* другой вид токена */ }
        return token;
    }

    // Для отчёта: номера, хеши и ключи заменяются, остаются только названия.
    function mask(value) {
        value = String(value);
        return value.replace(/[\w-]{25,}|[0-9a-f]{4,}(-[0-9a-f]{4,})+|\d{4,}|[0-9a-f]{12,}/gi, '<…>').slice(0, 90);
    }

    function count(list, name) {
        if (list[name] || Object.keys(list).length < 40) list[name] = (list[name] || 0) + 1;
    }

    // Пока вход и номер второго аккаунта не найдены, стоит смотреть и дальше.
    function searching() {
        return !sure() || (want && !callee);
    }

    function sure() {
        return session && session.state === 'ok';
    }

    // ---- находки ---------------------------------------------------------

    function useKey(value) {
        value = text(value);
        if (!value || value === key || value.length > 1024 || value.indexOf(';') >= 0) return;
        key = value;
        offerKey(value);
        tokens.forEach(function (item) { if (item.state !== 'ok') item.state = 'new'; });
        report();
    }

    // Токен WB привязан к ключу: в поле validation_key лежит ключ или его хеш.
    // Рядом бывают ключи других сайтов WB, поэтому каждому токену ищем свой.
    function offerKey(value) {
        value = text(value);
        if (value.length < 8 || value.length > 1024 || value.indexOf(';') >= 0 || keys.length > 60 ||
            keys.some(function (item) { return item.value === value; })) return;
        var item = { value: value, forms: [value] };
        keys.push(item);
        pair();
        if (!window.crypto || !crypto.subtle) return;
        crypto.subtle.digest('SHA-256', new TextEncoder().encode(value)).then(function (hash) {
            var bytes = Array.from(new Uint8Array(hash)), base = btoa(String.fromCharCode.apply(null, bytes));
            item.forms.push(bytes.map(function (b) { return ('0' + b.toString(16)).slice(-2); }).join(''), base,
                base.replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, ''));
            pair();
        }, function () {});
    }

    function pair() {
        tokens.forEach(function (item) {
            var claim = item.claims.validation_key;
            if (item.key || typeof claim !== 'string' || !claim) return;
            var own = keys.find(function (other) {
                return other.forms.indexOf(claim) >= 0 || other.forms.indexOf(claim.toLowerCase()) >= 0;
            });
            if (!own) return;
            item.key = own.value;
            if (item.state !== 'ok') item.state = 'new';
            report();
            setTimeout(probe, 0);
        });
    }

    function keyOf(item) {
        return item.key || key;
    }

    // Чем больше похоже на рабочий токен, тем раньше его проверяем и охотнее берём.
    function weight(item) {
        var claims = item.claims;
        return (item.used ? 16 : 0) + (claims.validation_key ? 8 : 0) + (item.key ? 4 : 0) +
            (/access_token/i.test(String(claims.type)) ? 6 : 0) -
            (/refresh/i.test(String(claims.type)) || /id_token/i.test(String(claims.type)) || (claims.phone && !claims.user) ? 6 : 0);
    }

    function best(list) {
        return list.reduce(function (top, item) { return !top || weight(item) >= weight(top) ? item : top; }, null);
    }

    function useToken(value, from) {
        value = text(value);
        if (!value) return null;
        for (var i = 0; i < tokens.length; i++) if (tokens[i].value === value) return tokens[i];
        var item = { value: value, from: from, state: 'new', tries: 0, user: '', claims: claimsOf(value), result: '' };
        tokens.push(item);
        // Старые отвергнутые уступают место новым: вход мог случиться только что.
        if (tokens.length > 12) {
            var old = tokens.findIndex(function (other) { return other.state === 'bad'; });
            tokens.splice(old < 0 ? 0 : old, 1);
        }
        pair();
        setTimeout(probe, 0);
        return item;
    }

    function report() {
        if (!session || !bridge) return;
        var message = JSON.stringify({ type: 'session', token: session.value, key: keyOf(session), user: session.user, sure: session.state === 'ok' });
        if (message === sent) return;
        sent = message;
        bridge.postMessage(message);
    }

    function accept(item, user) {
        item.state = 'ok';
        item.user = user;
        session = item;
        report();
    }

    function useCallee(value, from) {
        value = number(value);
        if (!value || !want || callee || (session && value === session.user)) return;
        callee = value;
        calleeFrom = from;
        if (bridge) bridge.postMessage(JSON.stringify({ type: 'callee', name: want, user: value }));
    }

    function first(object, names) {
        for (var i = 0; i < names.length; i++) {
            var value;
            try { value = object[names[i]]; } catch (_) { continue; }
            if (value !== undefined && value !== null && value !== '') return value;
        }
        return undefined;
    }

    function isWanted(object) {
        return userNames.some(function (name) {
            var value;
            try { value = object[name]; } catch (_) { return false; }
            if (typeof value !== 'string' || value.length > 300) return false;
            value = value.toLowerCase().replace(/^https:\/\/chat\.wb\.ru\//, '').replace(/^@/, '').replace(/\/$/, '');
            return value === want;
        });
    }

    // Обходит объект: токен и ключ по названиям полей, второй аккаунт по имени.
    function walk(value, from) {
        var seen = new WeakSet(), left = from === 'экран' ? 600 : 4000;
        (function next(node, parentId, depth) {
            if (left-- <= 0 || node === null || node === undefined) return;
            if (typeof node === 'string') return useText(node, from, depth);
            if (typeof node !== 'object' || depth > 8 || seen.has(node)) return;
            seen.add(node);
            if (node instanceof ArrayBuffer || ArrayBuffer.isView(node)) return useBytes(node, from);
            if (typeof Node === 'function' && node instanceof Node) return;
            if (node instanceof Map || node instanceof Set) {
                node.forEach(function (item) { next(item, '', depth + 1); });
                return;
            }
            var id = number(first(node, idNames));
            if (want && !callee && isWanted(node)) useCallee(id || parentId, from);
            if (!sure()) {
                useKey(first(node, keyNames));
                var token = first(node, tokenNames);
                if (token) {
                    var item = useToken(token, from);
                    var user = number(first(node, claimNames));
                    if (item && user && !item.owner) item.owner = user;
                }
            }
            Object.keys(node).forEach(function (name) {
                var child;
                try { child = node[name]; } catch (_) { return; }
                // Номер снаружи годится, только если внутри описание того же человека.
                next(child, /^(profile|info|userInfo|details)$/.test(name) ? id : '', depth + 1);
            });
        })(value, '', 0);
    }

    function useText(value, from, depth) {
        if (!searching() || value.length < 2 || value.length > scanLimit) return;
        if (!sure()) (value.match(jwt) || []).slice(0, 6).forEach(function (token) { useToken(trim(token), from); });
        var start = value.charAt(0);
        if ((depth || 0) < 4 && (start === '{' || start === '[')) {
            try { walk(JSON.parse(value), from); } catch (_) { /* не JSON */ }
        }
    }

    function useBytes(value, from) {
        if (!searching() || !value.byteLength || value.byteLength > scanLimit) return;
        var bytes = value instanceof ArrayBuffer ? new Uint8Array(value)
            : new Uint8Array(value.buffer, value.byteOffset, value.byteLength);
        useText(new TextDecoder('latin1').decode(bytes), from);
    }

    function use(value, from) {
        try {
            if (!searching()) return;
            if (typeof value === 'string') useText(value, from);
            else if (typeof Blob === 'function' && value instanceof Blob) {
                if (value.size <= scanLimit) value.arrayBuffer().then(function (data) { use(data, from); }, function () {});
            } else walk(value, from);
        } catch (_) { /* работе сайта наблюдение не мешает */ }
    }

    // ---- проверка у WB ---------------------------------------------------

    // WB объясняет отказ в теле ответа. Текст без значений токенов попадает в
    // отчёт: по нему видно, что именно WB теперь требует.
    function note(path, status, answer) {
        if (!answer || status < 400 || status === 405) return;
        try {
            answer.clone().text().then(function (body) {
                var line = mask(String(body || '').replace(/\s+/g, ' ')).trim();
                if (line) answers[mask(path) + ' → ' + status] = line.slice(0, 120);
            }, function () { /* тело не читается */ });
        } catch (_) { /* тело уже прочитано */ }
    }

    // Проверок бывает много (токенов и номеров несколько), а WB на частые запросы
    // отвечает 503. Поэтому между запросами держим паузу, а после 503 — большую.
    var lastAsk = 0, askGap = 500;

    function ask(path, options, token, tokenKey) {
        var now = Date.now();
        if (now < lastAsk + askGap) return Promise.resolve(0);
        lastAsk = now;
        var headers = options.headers || {};
        if (token) {
            headers.Authorization = 'Bearer ' + token;
            if (tokenKey) headers['x-wbid-sdk-validation-key'] = tokenKey;
        }
        options.headers = headers;
        options.credentials = token || options.site ? 'include' : 'omit';
        options.cache = 'no-store';
        return pageFetch.call(window, home + path, options).then(function (answer) {
            note(path, answer.status, answer);
            askGap = answer.status === 503 || answer.status === 429 ? 3000 : 500;
            return answer.status;
        }, function () { return 0; });
    }

    // Звонок без адресата: никому не звонит, но показывает, принят ли токен.
    function askCall(token, tokenKey, site) {
        return ask(callPath, {
            site: site,
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ calleeId: '', callType: 'CALL_TYPE_AUDIO', idempotencyKey: 'check-' + Date.now() })
        }, token, tokenKey);
    }

    function candidates(item) {
        var found = [];
        function add(id) {
            id = number(id);
            if (id && found.indexOf(id) < 0) found.push(id);
        }
        add(item.user);
        add(item.owner);
        claimNames.forEach(function (name) { add(item.claims[name]); });
        pageUsers.forEach(add);
        // Номер бывает и под другим именем или глубже: {"user": {"id": 5}}.
        (function deeper(node, about, depth) {
            Object.keys(node).forEach(function (name) {
                var value = node[name], fits = /user|account|profile|wbid|person/i.test(name);
                if (value && typeof value === 'object') { if (depth < 3) deeper(value, about || fits, depth + 1); }
                else if (typeof value !== 'boolean' && (fits || (about && /^(id|uid|uuid)$/i.test(name)))) add(value);
            });
        })(item.claims, false, 0);
        return found.slice(0, 10);
    }

    // Токен гостя или просроченный: с ним вход точно не выполнен.
    function useless(item) {
        var claims = item.claims, end = Number(claims.exp);
        if (end && end * 1000 < Date.now()) return true;
        return Object.keys(claims).some(function (name) {
            return (/anon|guest/i.test(name) && claims[name] && claims[name] !== 'false') ||
                (typeof claims[name] === 'string' && /^(anon|guest)/i.test(claims[name]));
        });
    }

    // WB вход не подтвердил, но человек говорит, что вошёл. Берём токен, которым
    // страница сама пользуется, а если такого нет — последний найденный.
    function trust() {
        if (session) return;
        var fit = tokens.filter(function (item) { return !useless(item) && candidates(item).length; });
        var chosen = best(fit);
        if (!chosen) return;
        chosen.user = candidates(chosen)[0];
        session = chosen;
        report();
    }

    // Канал звонков WB (wss://calls.wb.ru/v1/connect) у страницы закрывается
    // сразу. Проверяем его сами: так видно, соединение вообще не встаёт, или WB
    // закрывает его своим ответом, или его режет политика страницы.
    function probeCalls() {
        if (notes.csp && /connect-src|default-src/i.test(notes.csp)) {
            notes.calls = 'страница запрещает соединения: ' + notes.csp;
            return Promise.resolve();
        }
        notes.calls = 'проверяю';
        return new Promise(function (done) {
            var ws = null, finished = false;
            function finish(text) {
                if (finished) return;
                finished = true;
                notes.calls = text;
                if (ws) { try { ws.close(); } catch (_) { /* уже закрыт */ } }
                done();
            }
            try {
                ws = new WebSocket('wss://calls.wb.ru/v1/connect');
            } catch (e) {
                finish('не открылся: ' + (e && e.name));
                return;
            }
            ws.binaryType = 'arraybuffer';
            var timer = setTimeout(function () { finish('молчит 8 секунд'); }, 8000);
            ws.onopen = function () { notes.calls = 'соединение встало, жду ответ'; };
            ws.onmessage = function (event) {
                clearTimeout(timer);
                var size = event.data && event.data.byteLength ? event.data.byteLength : 0;
                finish('работает: WB прислал ' + size + ' байт');
            };
            ws.onerror = function () { clearTimeout(timer); finish('ошибка соединения (сеть или политика страницы)'); };
            ws.onclose = function (event) {
                clearTimeout(timer);
                finish('закрылся: код ' + event.code + (event.reason ? ', причина «' + mask(event.reason) + '»' : '') +
                    ', открывался ' + (event.wasClean ? 'да' : 'нет'));
            };
        });
    }

    // Номер аккаунта из ответа user-info (WB кладёт его под разными именами).
    function findUser(body) {
        var found = '';
        (function deep(node, depth) {
            if (!node || typeof node !== 'object' || depth > 3 || found) return;
            ['id', 'userId', 'user_id', 'wbid', 'uid'].some(function (name) {
                var value = node[name];
                if ((typeof value === 'string' || typeof value === 'number') && number(value)) {
                    found = String(number(value));
                    return true;
                }
                return false;
            });
            if (found) return;
            Object.keys(node).forEach(function (name) { deep(node[name], depth + 1); });
        })(body, 0);
        return found;
    }

    // Тот же запрос, что делает страница, только с нашим токеном: он и говорит,
    // принят вход или нет.
    function askInfo(item) {
        var now = Date.now();
        if (now < lastAsk + askGap) return Promise.resolve(0);
        lastAsk = now;
        var headers = { 'Content-Type': 'application/json' };
        if (item.value) headers.Authorization = 'Bearer ' + item.value;
        if (keyOf(item)) headers['x-wbid-sdk-validation-key'] = keyOf(item);
        return pageFetch.call(window, infoPath, {
            method: 'POST',
            headers: headers,
            body: '{}',
            credentials: 'include',
            cache: 'no-store'
        }).then(function (answer) {
            note(infoPath, answer.status, answer);
            askGap = answer.status === 503 || answer.status === 429 ? 3000 : 500;
            notes.info = 'POST ' + answer.status;
            if (answer.status !== 200) return answer.status;
            return answer.json().then(function (body) {
                use(body, 'проверка входа');
                accept(item, findUser(body) || candidates(item)[0] || '');
                return 200;
            }, function () {
                accept(item, candidates(item)[0] || '');
                return 200;
            });
        }, function () { notes.info = 'нет ответа'; return 0; });
    }

    function check(item) {
        var ids = candidates(item).slice(0, 2), statuses = [];
        item.state = 'checking';
        item.tries += 1;
        return askInfo(item).then(function (status) {
            statuses.push('вход ' + status);
            if (item.state === 'ok' || !ids.length) return;
            // Запасная зацепка: настройки профиля. 200 тоже значит «токен живой».
            return ids.reduce(function (before, id) {
                return before.then(function () {
                    if (item.state === 'ok') return;
                    return ask('/api/platform/v2/users/' + encodeURIComponent(id) + '/privacySettings', {}, item.value, keyOf(item)).then(function (status) {
                        statuses.push('профиль ' + status);
                        if (status === 200) accept(item, id);
                    });
                });
            }, Promise.resolve());
        }).then(function () {
            item.result = statuses.join(', ');
            if (item.state !== 'ok') item.state = item.tries < 3 ? 'retry' : 'bad';
        });
    }

    // WB отвечает 500, если долбить его проверками: в записях каждый такой ответ
    // шёл за доли секунды до обрыва звонка. Поэтому между проверками пауза.
    var lastProbe = 0, probeGap = 20000;

    function probe() {
        if (probing || sure()) return;
        var item = best(tokens.filter(function (other) { return other.state === 'new'; }));
        if (!item) return;
        if (Date.now() < lastProbe + probeGap) return;
        lastProbe = Date.now();
        probing = true;
        check(item).catch(function () {}).then(function () {
            probing = false;
            if (notes.info === 'POST 500' || notes.info === 'нет ответа') probeGap = 60000;
            setTimeout(probe, probeGap);
        });
    }

    // Сайт мог восстановить вход сам и токен больше не просить. Вход по СМС
    // занимает минуты, поэтому спрашиваем не только в начале.
    function askToken() {
        if (asking || sure()) return;
        asking = true;
        asked += 1;
        // WB на GET отвечает 405, а на POST без полей — 400: этим запросом вход
        // не восстановить, токен уже лежит в куках страницы. Поэтому пробуем один
        // раз и только когда живого токена нет вовсе.
        pageFetch.call(window, tokenPath, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: '{}',
            credentials: 'include',
            cache: 'no-store'
        }).then(function (answer) {
            notes.token = 'POST ' + answer.status;
            note(tokenPath, answer.status, answer);
            if (answer.status !== 200) return;
            return answer.json().then(function (body) { use(body, 'ответ с токеном'); });
        }).catch(function () { notes.token = 'нет ответа'; }).then(function () { asking = false; });
    }

    // ---- наблюдение за страницей -----------------------------------------

    function sawToken(address, token, headerKey, from) {
        var url = new URL(address, document.baseURI);
        if (url.origin !== home) return null;
        useKey(headerKey);
        var item = useToken(token, from);
        var own = ownPath.exec(url.pathname);
        var user = own ? number(decodeURIComponent(own[1])) : '';
        if (user && pageUsers.indexOf(user) < 0 && pageUsers.length < 6) pageUsers.push(user);
        // Сайт перешёл на другой токен: обновил его или вошли в другой аккаунт.
        if (sure() && item && item.state === 'new') check(item).catch(function () {});
        return item ? { item: item, user: user } : null;
    }

    function answered(seen, status) {
        if (!seen || status < 200 || status > 299) return;
        seen.item.used = true;
        if (seen.user && status === 200) accept(seen.item, seen.user);
    }

    function calling(address) {
        return want && !callee && /call/i.test(address);
    }

    function sawBody(address, body) {
        if (!calling(address)) return;
        try {
            if (ArrayBuffer.isView(body) || body instanceof ArrayBuffer) body = new TextDecoder().decode(body);
            // Человек сам нажал «Позвонить»: в запросе есть номер, которому звонят.
            if (typeof body === 'string' && body.length <= 8192) useCallee(JSON.parse(body).calleeId, 'звонок на странице');
        } catch (_) { /* другой вид запроса */ }
    }

    // Как сайт звонит сам: названия полей и заголовков без значений. По ним видно,
    // чем запрос сервера отличается от настоящего.
    function sawCall(method, address, names, body) {
        var url = new URL(address, document.baseURI);
        if (!/call/i.test(url.pathname) || url.origin !== home) return;
        var fields = '';
        try { if (typeof body === 'string' && body.length <= 8192) fields = Object.keys(JSON.parse(body)).map(mask).join(' '); } catch (_) { /* не JSON */ }
        count(calls, method.toUpperCase() + ' ' + mask(url.pathname) + ' [' + names.map(mask).join(' ') + '] {' + fields + '}');
    }

    function sawAnswer(method, address, status) {
        var url = new URL(address, document.baseURI);
        if (/\.(js|css|wasm|svg|png|webp|jpe?g|woff2?|ico|json)$/i.test(url.pathname)) return false;
        count(requests, method.toUpperCase() + ' ' + (url.origin === home ? '' : url.host) + mask(url.pathname) + ' → ' + status);
        return url.origin === home;
    }

    function bearerOf(header) {
        var found = /^Bearer\s+(\S+)$/i.exec(header('authorization') || '');
        return found ? found[1] : '';
    }

    window.fetch = function (input, options) {
        var request = typeof Request === 'function' && input instanceof Request ? input : null;
        try {
            // После отправки тело запроса уже не прочитать.
            if (request && calling(request.url)) request.clone().text().then(function (body) { sawBody(request.url, body); }, function () {});
        } catch (_) { /* работе сайта наблюдение не мешает */ }
        var answer = pageFetch.apply(this, arguments);
        try {
            var address = request ? request.url : String(input);
            var method = String((options && options.method) || (request && request.method) || 'GET');
            var headers = new Headers((options && options.headers) || (request ? request.headers : undefined));
            var bearer = bearerOf(function (name) { return headers.get(name); });
            var seen = bearer && sawToken(address, bearer, headers.get('x-wbid-sdk-validation-key'), 'запрос страницы');
            sawBody(address, options && options.body);
            sawCall(method, address, Array.from(headers.keys()), options && options.body);
            answer.then(function (result) {
                answered(seen, result.status);
                if (!sawAnswer(method, address, result.status) || !searching() || !result.body) return;
                var type = result.headers.get('content-type') || '';
                var size = Number(result.headers.get('content-length'));
                // Потоки и файлы не трогаем: их копия только занимала бы память.
                if (/stream|grpc|video|audio|image/.test(type) && !size || size > scanLimit) return;
                return result.clone().arrayBuffer().then(function (data) {
                    use(/json|text/.test(type) ? new TextDecoder().decode(data) : data, 'ответ сайта');
                });
            }).catch(function () {});
        } catch (_) { /* работе сайта наблюдение не мешает */ }
        return answer;
    };

    var xhr = XMLHttpRequest.prototype, open = xhr.open, setHeader = xhr.setRequestHeader, send = xhr.send;
    var opened = new WeakMap();
    xhr.open = function (method, address) {
        opened.set(this, { method: String(method), address: String(address), headers: {} });
        return open.apply(this, arguments);
    };
    xhr.setRequestHeader = function (name, value) {
        var request = opened.get(this);
        if (request) request.headers[String(name).toLowerCase()] = String(value);
        return setHeader.apply(this, arguments);
    };
    xhr.send = function (body) {
        try {
            var self = this, request = opened.get(this);
            if (request) {
                var bearer = bearerOf(function (name) { return request.headers[name]; });
                var seen = bearer && sawToken(request.address, bearer, request.headers['x-wbid-sdk-validation-key'], 'запрос страницы');
                sawBody(request.address, body);
                sawCall(request.method, request.address, Object.keys(request.headers), body);
                this.addEventListener('load', function () {
                    try {
                        answered(seen, self.status);
                        if (!sawAnswer(request.method, request.address, self.status) || !searching()) return;
                        use(self.responseType === '' || self.responseType === 'text' ? self.responseText : self.response, 'ответ сайта');
                    } catch (_) { /* ответ в другом виде */ }
                });
            }
        } catch (_) { /* работе сайта наблюдение не мешает */ }
        return send.apply(this, arguments);
    };

    // Оборачивает конструктор, не меняя его поведения.
    function watch(name, created) {
        var original = window[name];
        if (typeof original !== 'function') return;
        window[name] = new Proxy(original, {
            construct: function (target, args, self) {
                var made = Reflect.construct(target, args, self);
                try { created(made, args); } catch (_) { /* работе сайта наблюдение не мешает */ }
                return made;
            }
        });
    }

    function placeOf(address) {
        var url = new URL(address, document.baseURI);
        return url.protocol + '//' + url.host + mask(url.pathname);
    }

    watch('WebSocket', function (socket, args) {
        var place = placeOf(args[0]);
        count(sockets, place);
        use(String(args[0]), 'адрес сокета');
        if (args[1]) use([].concat(args[1]).join(' '), 'протокол сокета');
        var write = socket.send;
        socket.send = function (data) {
            count(sockets, place + (typeof data === 'string' ? ' ↑ текст' : ' ↑ байты'));
            use(data, 'сокет, от страницы');
            return write.apply(this, arguments);
        };
        socket.addEventListener('message', function (event) {
            count(sockets, place + (typeof event.data === 'string' ? ' ↓ текст' : ' ↓ байты'));
            use(event.data, 'сокет, от WB');
        });
    });
    // Звонок страницы: через какой TURN он идёт. Логин и пароль не пишем.
    watch('RTCPeerConnection', function (_, args) {
        [].concat((args[0] && args[0].iceServers) || []).forEach(function (server) {
            [].concat(server.urls || server.url || []).forEach(function (address) {
                count(calls, 'сервер ' + String(address).slice(0, 80) + (server.credential ? ' с паролем' : ''));
            });
        });
    });
    ['WebTransport', 'EventSource'].forEach(function (name) {
        watch(name, function (_, args) { count(sockets, name + ' ' + placeOf(args[0])); });
    });
    watch('Worker', function (worker, args) {
        count(sockets, 'Worker ' + mask(new URL(args[0], document.baseURI).pathname));
        var write = worker.postMessage;
        worker.postMessage = function (data) {
            use(data, 'сообщение воркеру');
            return write.apply(this, arguments);
        };
        worker.addEventListener('message', function (event) { use(event.data, 'сообщение от воркера'); });
    });

    // Новая версия сайта хранит вход зашифрованным: смотрим, что она расшифровала.
    if (window.SubtleCrypto) {
        var decrypt = SubtleCrypto.prototype.decrypt, encrypt = SubtleCrypto.prototype.encrypt;
        SubtleCrypto.prototype.decrypt = function () {
            var answer = decrypt.apply(this, arguments);
            answer.then(function (data) { use(data, 'расшифровка на странице'); }, function () {});
            return answer;
        };
        SubtleCrypto.prototype.encrypt = function (_, __, data) {
            use(data, 'шифрование на странице');
            return encrypt.apply(this, arguments);
        };
    }

    // Чтобы узнать номер, человек может нажать на странице «Позвонить». Микрофон
    // для этого не нужен: сайт получает тишину.
    var media = navigator.mediaDevices, microphone = media && media.getUserMedia;
    if (microphone) media.getUserMedia = function (wish) {
        if (!want || callee || (wish && wish.video)) return microphone.apply(media, arguments);
        return Promise.resolve(new AudioContext().createMediaStreamDestination().stream);
    };

    // ---- хранилища и экран -----------------------------------------------

    function scanStorage() {
        ['localStorage', 'sessionStorage'].forEach(function (name) {
            try {
                var store = window[name];
                for (var i = 0; i < store.length && i < 200; i++) {
                    var item = store.key(i);
                    places[name + ': ' + mask(item)] = 1;
                    use(store.getItem(item), name);
                }
            } catch (_) { /* хранилище закрыто */ }
        });
    }

    function scanDatabase(info) {
        return new Promise(function (done) {
            var request = indexedDB.open(info.name);
            // Базу, которой нет, не создаём.
            request.onupgradeneeded = function () { request.transaction.abort(); };
            request.onerror = done;
            request.onblocked = done;
            request.onsuccess = function () {
                var db = request.result;
                db.onversionchange = function () { db.close(); };
                var stores = Array.from(db.objectStoreNames);
                Promise.all(stores.map(function (name) {
                    return new Promise(function (next) {
                        try {
                            var all = db.transaction(name).objectStore(name).getAll(null, 60);
                            all.onerror = next;
                            all.onsuccess = function () {
                                places['IndexedDB: ' + mask(info.name) + '/' + mask(name) + ' (' + all.result.length + ')'] = 1;
                                use(all.result, 'IndexedDB ' + mask(info.name));
                                next();
                            };
                        } catch (_) { next(); }
                    });
                })).then(function () { db.close(); done(); });
            };
        });
    }

    function scanAll() {
        scanned = Date.now();
        scanStorage();
        if (!window.indexedDB || !indexedDB.databases) return Promise.resolve();
        return indexedDB.databases().then(function (list) {
            return Promise.all(list.slice(0, 12).map(scanDatabase));
        }).catch(function () {});
    }

    // Имя видно на экране: рядом с ним страница держит и данные этого человека.
    function scanScreen() {
        if (!want || callee || !document.body) return;
        var walker = document.createTreeWalker(document.body, 4), node, found = 0, known = new WeakSet();
        while ((node = walker.nextNode()) && found < 6) {
            var value = String(node.nodeValue).trim().toLowerCase();
            if (value !== '@' + want && value !== want && value !== 'chat.wb.ru/' + want) continue;
            found += 1;
            notes.screen = 'имя видно на странице';
            var element = node.parentElement;
            for (var up = 0; element && up < 12 && !callee; up++, element = element.parentElement) {
                Object.keys(element).forEach(function (name) {
                    if (!/^__(react|vue|svelte|solid)/.test(name) && name.charAt(0) !== '$') return;
                    var fiber = element[name];
                    if (name.indexOf('__reactFiber') !== 0) return use(fiber, 'экран');
                    for (var step = 0; fiber && step < 40 && !callee && !known.has(fiber); step++, fiber = fiber.return) {
                        known.add(fiber);
                        use(fiber.memoizedProps, 'экран');
                    }
                });
            }
        }
    }

    // ---- отчёт -----------------------------------------------------------

    function reason() {
        if (sure()) return 'ok';
        if (session) return 'unsure';
        if (!tokens.length) return 'no-token';
        if (tokens.every(function (item) { return item.result === 'нет номера аккаунта'; })) return 'no-user';
        return 'refused';
    }

    function describe() {
        var lines = ['Страница: ' + mask(location.pathname) + ', вход: ' + reason(),
            'Запрос токена: ' + (notes.token || 'не было') + ', попыток ' + asked + ', ключ проверки ' + (key ? 'есть' : 'нет')];
        tokens.forEach(function (item) {
            lines.push('Токен (' + item.from + '): ' + item.state + (item.used ? ', страница им пользуется' : '') + (useless(item) ? ', гость или просрочен' : '') + (item.key ? ', ключ от него найден' : '') + ', ответы WB: ' + (item.result || 'нет') +
                ', ' + ['type', 'client_id', 'aud', 'version'].filter(function (name) { return item.claims[name] !== undefined; })
                    .map(function (name) { return name + '=' + mask(JSON.stringify(item.claims[name])); }).join(' ') + ', поля: ' + (Object.keys(item.claims).map(mask).join(' ') || 'не читаются'));
        });
        if (notes.info) lines.push('Проверка входа (user-info): ' + notes.info);
        if (notes.calls) lines.push('Канал звонков WB: ' + notes.calls);
        if (notes.csp) lines.push('Запрет страницы (CSP): ' + notes.csp);
        if (notes.site) lines.push('Звонок по одним кукам: ' + notes.site);
        if (control) lines.push('Звонок без токена: ' + control);
        if (want) lines.push('Второй аккаунт: ' + (callee ? 'найден (' + calleeFrom + ')' : 'не найден, ' + (notes.screen || 'имени на странице нет')));
        function list(title, from) {
            var names = Object.keys(from);
            if (names.length) lines.push(title + ': ' + names.slice(0, 40).map(function (name) {
                return name + (from[name] > 1 ? ' ×' + from[name] : '');
            }).join('; ').slice(0, 1800));
        }
        Object.keys(answers).slice(0, 20).forEach(function (name) {
            lines.push('Ответ WB ' + name + ': ' + answers[name]);
        });
        list('Звонок сайта', calls);
        list('Связь', sockets);
        list('Запросы', requests);
        list('Хранилища', places);
        var name = want && new RegExp(want.replace(/[.\-]/g, '\\$&'), 'gi');
        return name ? lines.map(function (line) { return line.replace(name, '<имя>'); }) : lines;
    }

    // Приложение зовёт это само и по кнопке «Проверить вход».
    window.__mrttWb = {
        find: function (name) {
            name = String(name || '').toLowerCase();
            if (name === want) return;
            want = name;
            callee = '';
            scanned = 0;
        },
        seen: function (address, token, headerKey) {
            try {
                if (token) sawToken(address, token, headerKey, 'запрос из приложения');
                else count(requests, mask(new URL(address).pathname) + ' (фон)');
            } catch (_) { /* чужой адрес */ }
        },
        cookies: function (value) {
            value.split(';').forEach(function (part) {
                var at = part.indexOf('=');
                if (at < 1) return;
                var name = part.slice(0, at).trim();
                places['cookie: ' + mask(name)] = 1;
                var content = part.slice(at + 1).trim();
                try { content = decodeURIComponent(content); } catch (_) { /* обычное значение */ }
                if (name === 'wbid-sdk-validation-key') useKey(content);
                else offerKey(content);
                use(content, 'cookie');
            });
        },
        check: function () {
            tokens.forEach(function (item) { if (item.state !== 'ok') { item.state = 'new'; item.tries = 0; } });
            askCall('', '', true).then(function (status) { notes.site = status; });
            setTimeout(probeCalls, 1500);
            askToken();
            scanAll().then(function () {
                scanScreen();
                setTimeout(probe, 500);
                setTimeout(function () {
                    trust();
                    if (bridge) bridge.postMessage(JSON.stringify({ type: 'report', reason: reason(), lines: describe() }));
                }, 6000);
            });
        }
    };

    setInterval(function () {
        ticks += 1;
        if (!searching()) return;
        if (!sure()) {
            // Запрос токена и повторные проверки — только по кнопке: своими
            // частыми запросами мы мешали самой странице WB.
            if (ticks % 10 === 0) tokens.forEach(function (item) { if (item.state === 'retry') item.state = 'new'; });
            probe();
        }
        if (Date.now() - scanned > 15000) scanAll();
        scanScreen();
    }, 3000);
})();
