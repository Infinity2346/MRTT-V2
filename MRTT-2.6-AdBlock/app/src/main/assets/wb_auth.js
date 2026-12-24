// Вход в WB Chat: сообщает приложению токен, ключ проверки и номер аккаунта,
// которые страница chat.wb.ru и так держит у себя. Ничего на странице не меняет.
//
// На странице входа у WB есть и анонимный токен. Поэтому вход считается
// выполненным, только когда сам WB отдал с этим токеном настройки аккаунта.
(function () {
    'use strict';
    var home = 'https://chat.wb.ru';
    if (window !== window.top || location.origin !== home || window.__mrttWbAuth) return;
    window.__mrttWbAuth = true;

    var tokenPath = '/oauth-bff/api/v1/token';
    var ownPath = /^\/api\/platform\/v\d+\/users\/([^/]+)\/(privacySettings|contacts)(\/|$)/;
    var bridge = window.MrttWbAuth;
    var pageFetch = window.fetch;
    var token = '', key = '', user = '', previous = '', sent = '';
    var asked = 0, probes = 0, probing = false;

    function text(value) {
        return typeof value === 'string' && value && !/[^!-~]/.test(value) ? value : '';
    }

    function number(value) {
        var id = typeof value === 'number' ? String(value) : text(value);
        return /^[A-Za-z0-9_.:-]{1,128}$/.test(id) && id !== '.' && id !== '..' ? id : '';
    }

    function report() {
        if (!token || !user || !bridge) return;
        var message = JSON.stringify({ token: token, key: key, user: user });
        if (message === sent) return;
        sent = message;
        bridge.postMessage(message);
    }

    function useKey(value) {
        value = text(value);
        if (value && value !== key) {
            key = value;
            probes = 0;
            report();
        }
    }

    function useToken(value) {
        value = text(value);
        if (!value || value === token) return;
        token = value;
        previous = user || previous;
        user = '';
        probes = 0;
    }

    function useUser(value, forToken) {
        value = number(value);
        if (!value || forToken !== token) return;
        user = value;
        report();
    }

    function useAnswer(body) {
        if (!body || typeof body !== 'object') return;
        useKey(body.validationKey || body.validation_key);
        useToken(body.accessToken || body.access_token);
    }

    // Номера, которые могут быть номером аккаунта: из самого токена.
    function candidates() {
        var found = previous ? [previous] : [];
        try {
            var part = token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/');
            var claims = JSON.parse(atob(part + '==='.slice((part.length + 3) % 4)));
            ['sub', 'uid', 'userId', 'user_id', 'wbid', 'wbUserId', 'accountId', 'account_id'].forEach(function (name) {
                var id = number(claims[name]);
                if (id && found.indexOf(id) < 0) found.push(id);
            });
        } catch (_) { /* токен не читается — номер придёт из запроса страницы */ }
        return found;
    }

    // Спрашивает у WB настройки аккаунта: ответ 200 подтверждает и токен, и номер.
    function probe() {
        if (probing || !token || user || probes >= 10) return;
        var ids = candidates(), current = token;
        if (!ids.length) return;
        probing = true;
        probes += 1;
        var headers = { Authorization: 'Bearer ' + current };
        if (key) headers['x-wbid-sdk-validation-key'] = key;
        (function next(i) {
            if (i >= ids.length || current !== token || user) {
                probing = false;
                return;
            }
            pageFetch.call(window, home + '/api/platform/v2/users/' + encodeURIComponent(ids[i]) + '/privacySettings',
                { headers: headers, credentials: 'include', cache: 'no-store' }).then(function (answer) {
                if (answer.status === 200) useUser(ids[i], current);
                next(i + 1);
            }, function () { next(i + 1); });
        })(0);
    }

    function look(address, header) {
        var url = new URL(address, document.baseURI);
        if (url.origin !== home) return null;
        if (url.pathname === tokenPath) return { answer: true };
        var bearer = /^Bearer\s+(\S+)$/i.exec(header('authorization') || '');
        if (!bearer) return null;
        useToken(bearer[1]);
        useKey(header('x-wbid-sdk-validation-key'));
        var own = ownPath.exec(url.pathname);
        return own ? { user: decodeURIComponent(own[1]), token: token } : null;
    }

    window.fetch = function (input, options) {
        var answer = pageFetch.apply(this, arguments);
        try {
            var request = input instanceof Request ? input : null;
            var headers = new Headers((options && options.headers) || (request ? request.headers : undefined));
            var seen = look(request ? request.url : input, function (name) { return headers.get(name); });
            if (seen) answer.then(function (result) {
                if (result.status !== 200) return;
                if (seen.answer) return result.clone().json().then(useAnswer);
                useUser(seen.user, seen.token);
            }).catch(function () {});
        } catch (_) { /* работе сайта наблюдение не мешает */ }
        return answer;
    };

    var xhr = XMLHttpRequest.prototype, open = xhr.open, setHeader = xhr.setRequestHeader, send = xhr.send;
    var requests = new WeakMap();
    xhr.open = function (method, address) {
        requests.set(this, { address: address, headers: {} });
        return open.apply(this, arguments);
    };
    xhr.setRequestHeader = function (name, value) {
        var request = requests.get(this);
        if (request) request.headers[String(name).toLowerCase()] = String(value);
        return setHeader.apply(this, arguments);
    };
    xhr.send = function () {
        try {
            var self = this, request = requests.get(this);
            var seen = request && look(request.address, function (name) { return request.headers[name]; });
            if (seen) this.addEventListener('load', function () {
                if (self.status !== 200) return;
                if (!seen.answer) return useUser(seen.user, seen.token);
                try {
                    useAnswer(self.responseType === 'json' ? self.response : JSON.parse(self.responseText));
                } catch (_) { /* ответ в другом виде */ }
            });
        } catch (_) { /* работе сайта наблюдение не мешает */ }
        return send.apply(this, arguments);
    };

    // Страница могла восстановить вход сама и токен больше не просить.
    function tick() {
        if (!token && asked < 6) {
            asked += 1;
            pageFetch.call(window, tokenPath, { credentials: 'include', cache: 'no-store' }).then(function (answer) {
                if (answer.status === 200) return answer.json().then(useAnswer);
            }).catch(function () {});
        }
        probe();
    }
    setInterval(tick, 3000);
})();
